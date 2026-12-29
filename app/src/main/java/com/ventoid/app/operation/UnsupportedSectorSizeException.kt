package com.ventoid.app.operation

import com.ventoid.app.installer.VentoyConstants
import java.io.IOException

internal class UnsupportedSectorSizeException(val sectorSizeBytes: Int) :
    IOException("Only 512-byte sectors are supported (got $sectorSizeBytes bytes)")

/** Apply the same limits on preflight and every reopened USB session. */
internal fun checkedCapacityBytes(blocks: Long, blockSize: Int): Long {
    if (blockSize != VentoyConstants.SECTOR_SIZE) throw UnsupportedSectorSizeException(blockSize)
    if (blocks <= 0L || blocks > Long.MAX_VALUE / blockSize) throw IOException("Invalid drive capacity")
    return blocks * blockSize
}
