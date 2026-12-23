package io.github.gplaider.libusboid

/**
 * Low-level SCSI BOT transfer result returned by pass-through commands
 * (SAT ATA PASS-THROUGH, NVMe vendor pass-through, INQUIRY, VERIFY).
 */
data class ScsiTransferResult(
    val cswStatus: Int,
    val residue: Long,
    val bytesTransferred: Int,
    val senseBytes: ByteArray?,
) {
    val passed: Boolean
        get() = cswStatus == BulkOnlyConstants.CSW_STATUS_PASSED

    val parsedSense: ScsiSense?
        get() = senseBytes?.let { ScsiSense.parse(it) }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ScsiTransferResult) return false
        return cswStatus == other.cswStatus &&
            residue == other.residue &&
            bytesTransferred == other.bytesTransferred &&
            senseBytes.contentEquals(other.senseBytes)
    }

    override fun hashCode(): Int {
        var result = cswStatus
        result = 31 * result + residue.hashCode()
        result = 31 * result + bytesTransferred
        result = 31 * result + (senseBytes?.contentHashCode() ?: 0)
        return result
    }
}

interface ScsiPassthrough {
    fun execute(
        commandBlock: ByteArray,
        data: ByteArray?,
        dataLength: Int,
        dataIn: Boolean,
        dataOffset: Int = 0,
    ): ScsiTransferResult
}

data class AtaReturnRegisters(
    val error: Int,
    val sectorCount: Int,
    val lbaLow: Int,
    val lbaMid: Int,
    val lbaHigh: Int,
    val device: Int,
    val status: Int,
)

/**
 * Parses SAT ATA Status Return Descriptor (descriptor code 0x09, length 0x0C)
 * from SCSI descriptor-format sense data (response code 0x72 or 0x73).
 */
object AtaSenseDescriptorParser {
    fun parse(sense: ByteArray?): AtaReturnRegisters? {
        if (sense == null || sense.size < 22) return null
        val responseCode = sense[0].toInt() and 0x7f
        if (responseCode != 0x72 && responseCode != 0x73) return null
        val additionalLength = sense[7].toInt() and 0xff
        val end = minOf(sense.size, 8 + additionalLength)
        var offset = 8
        while (offset + 2 <= end) {
            val descCode = sense[offset].toInt() and 0xff
            val descLen = sense[offset + 1].toInt() and 0xff
            if (descCode == 0x09 && descLen >= 12 && offset + 14 <= end) {
                return AtaReturnRegisters(
                    error = sense[offset + 3].toInt() and 0xff,
                    sectorCount = sense[offset + 5].toInt() and 0xff,
                    lbaLow = sense[offset + 7].toInt() and 0xff,
                    lbaMid = sense[offset + 9].toInt() and 0xff,
                    lbaHigh = sense[offset + 11].toInt() and 0xff,
                    device = sense[offset + 12].toInt() and 0xff,
                    status = sense[offset + 13].toInt() and 0xff,
                )
            }
            offset += 2 + descLen
        }
        return null
    }
}
