package io.github.gplaider.libusboid

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

/**
 * Deterministic in-memory USB Mass Storage BOT + SCSI target with sparse block storage
 * (supporting >2 TiB LBAs) and programmable fault injection.
 */
internal class FakeUsbStoragePipe(
    var lastBlockAddress: Long = 1023L,
    var reportedBlockSize: Int = 512,
    override val interfaceId: Int = 0,
    override val alternateSetting: Int = 0,
    override val inEndpointAddress: Int = 0x81,
    override val outEndpointAddress: Int = 0x02,
    override val inMaxPacketSize: Int = 512,
    override val outMaxPacketSize: Int = 512,
    override val label: String = "Fake USB Storage",
) : UsbBulkPipe {

    data class RecordedCommand(
        val tag: Int,
        val lun: Byte,
        val dataLength: Int,
        val dataIn: Boolean,
        val cdb: ByteArray,
    ) {
        val opcode: Int
            get() = cdb[0].toInt() and 0xff
    }

    data class ControlRecord(
        val requestType: Int,
        val request: Int,
        val value: Int,
        val index: Int,
    )

    var mapSector: (Long) -> Long = { it }
    val blocks = HashMap<Long, ByteArray>()
    val commands = mutableListOf<RecordedCommand>()
    val controlTransfers = mutableListOf<ControlRecord>()
    val outChunkSizes = mutableListOf<Int>()

    var claimInterfaceResult: Boolean = true
    var setInterfaceResult: Boolean = true
    var resetControlResult: Int = 0
    var clearHaltInResult: Int = 0
    var clearHaltOutResult: Int = 0

    var claimed: Boolean = false
    var released: Boolean = false
    var closed: Boolean = false

    var turFailCount: Int = 0
    var unsupportedSyncCache: Boolean = false
    var failSyncCacheMediumError: Boolean = false
    var flushCount: Int = 0

    /** Optional queued overrides for the next bulkIn / bulkOut call (return null to run normal logic). */
    val bulkInOverrides = ArrayDeque<(ByteArray, Int, Int) -> Int?>()
    val bulkOutOverrides = ArrayDeque<(ByteArray, Int, Int) -> Int?>()

    /** Optional hook invoked right before emitting CSW bytes; can replace the CSW bytes. */
    var nextCswTransform: ((ByteArray) -> ByteArray)? = null

    /** Optional hook invoked on raw/custom opcodes (returns status, residue, dataIn bytes, sense). */
    var customCommandHandler: ((RecordedCommand) -> CustomResponse?)? = null

    data class CustomResponse(
        val status: Int,
        val residue: Long = 0L,
        val dataIn: ByteArray? = null,
        val sense: ByteArray? = null,
        val stallDataPhase: Boolean = false,
    )

    private enum class Phase { CBW, DATA_IN, DATA_OUT, CSW }

    private var phase = Phase.CBW
    private var activeTag = 0
    private var activeStatus = BulkOnlyConstants.CSW_STATUS_PASSED
    private var activeResidue = 0L
    private var pendingIn: ByteArray = ByteArray(0)
    private var pendingInPos = 0
    private var pendingOut: ByteArray = ByteArray(0)
    private var pendingOutPos = 0
    private var pendingWriteLba = 0L
    private var pendingWriteBlocks = 0
    private var pendingStallDataIn = false
    private var lastSense: ByteArray = ByteArray(18)

    fun setBlock(lba: Long, content: ByteArray) {
        require(content.size == reportedBlockSize)
        blocks[lba] = content.copyOf()
    }

    fun getBlock(lba: Long): ByteArray =
        blocks[lba]?.copyOf() ?: ByteArray(reportedBlockSize)

    override fun claimInterface(force: Boolean): Boolean {
        if (!claimInterfaceResult) return false
        claimed = true
        return true
    }

    override fun setInterface(): Boolean = setInterfaceResult

    override fun releaseInterface(): Boolean {
        released = true
        claimed = false
        return true
    }

    override fun close() {
        closed = true
    }

    override fun controlTransfer(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        buffer: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): Int {
        controlTransfers.add(ControlRecord(requestType, request, value, index))
        if (request == BulkOnlyConstants.MASS_STORAGE_RESET) {
            if (resetControlResult >= 0) {
                phase = Phase.CBW
                pendingIn = ByteArray(0)
                pendingOut = ByteArray(0)
            }
            return resetControlResult
        }
        if (request == BulkOnlyConstants.USB_REQ_CLEAR_FEATURE &&
            value == BulkOnlyConstants.USB_FEATURE_ENDPOINT_HALT
        ) {
            return if (index == inEndpointAddress) {
                if (clearHaltInResult >= 0 && pendingStallDataIn) {
                    pendingStallDataIn = false
                    phase = Phase.CSW
                }
                clearHaltInResult
            } else {
                clearHaltOutResult
            }
        }
        return 0
    }

    override fun bulkOut(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        if (bulkOutOverrides.isNotEmpty()) {
            val overrideResult = bulkOutOverrides.removeFirst().invoke(buffer, offset, length)
            if (overrideResult != null) return overrideResult
        }
        return when (phase) {
            Phase.CBW -> handleCbw(buffer, offset, length)
            Phase.DATA_OUT -> {
                outChunkSizes.add(length)
                val toCopy = minOf(length, pendingOut.size - pendingOutPos)
                System.arraycopy(buffer, offset, pendingOut, pendingOutPos, toCopy)
                pendingOutPos += toCopy
                if (pendingOutPos == pendingOut.size) {
                    commitWrite()
                    phase = Phase.CSW
                }
                toCopy
            }
            else -> -1
        }
    }

    override fun bulkIn(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        if (bulkInOverrides.isNotEmpty()) {
            val overrideResult = bulkInOverrides.removeFirst().invoke(buffer, offset, length)
            if (overrideResult != null) return overrideResult
        }
        return when (phase) {
            Phase.DATA_IN -> {
                if (pendingStallDataIn) return -1
                val toCopy = minOf(length, pendingIn.size - pendingInPos)
                System.arraycopy(pendingIn, pendingInPos, buffer, offset, toCopy)
                pendingInPos += toCopy
                if (pendingInPos == pendingIn.size) {
                    phase = Phase.CSW
                }
                toCopy
            }
            Phase.CSW -> {
                var csw = buildCsw(activeTag, activeResidue, activeStatus)
                nextCswTransform?.let { transform ->
                    nextCswTransform = null
                    csw = transform(csw)
                }
                val toCopy = minOf(length, csw.size)
                System.arraycopy(csw, 0, buffer, offset, toCopy)
                phase = Phase.CBW
                toCopy
            }
            else -> -1
        }
    }

    private fun handleCbw(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length != BulkOnlyConstants.CBW_SIZE) return -1
        val bb = ByteBuffer.wrap(buffer, offset, length).order(ByteOrder.LITTLE_ENDIAN)
        val sig = bb.int
        if (sig != BulkOnlyConstants.CBW_SIGNATURE) return -1
        val tag = bb.int
        val dataLen = bb.int
        val flags = bb.get().toInt() and 0xff
        val lun = bb.get()
        val cbLen = bb.get().toInt() and 0xff
        val cdb = ByteArray(cbLen)
        bb.get(cdb)

        val record = RecordedCommand(
            tag = tag,
            lun = lun,
            dataLength = dataLen,
            dataIn = (flags and BulkOnlyConstants.FLAG_IN) != 0,
            cdb = cdb,
        )
        commands.add(record)

        activeTag = tag
        activeStatus = BulkOnlyConstants.CSW_STATUS_PASSED
        activeResidue = 0L
        pendingStallDataIn = false

        val custom = customCommandHandler?.invoke(record)
        if (custom != null) {
            activeStatus = custom.status
            activeResidue = custom.residue
            if (custom.sense != null) lastSense = custom.sense
            if (custom.stallDataPhase) {
                pendingStallDataIn = true
                phase = Phase.DATA_IN
            } else if (custom.dataIn != null && dataLen > 0) {
                pendingIn = custom.dataIn
                pendingInPos = 0
                phase = Phase.DATA_IN
            } else {
                phase = Phase.CSW
            }
            return length
        }

        when (record.opcode) {
            Scsi.TEST_UNIT_READY -> {
                if (turFailCount > 0) {
                    turFailCount--
                    setFixedSense(senseKey = 0x02, asc = 0x04, ascq = 0x01)
                    activeStatus = BulkOnlyConstants.CSW_STATUS_FAILED
                }
                phase = Phase.CSW
            }
            Scsi.REQUEST_SENSE -> {
                val alloc = cdb[4].toInt() and 0xff
                pendingIn = ByteArray(minOf(dataLen, alloc)).also { dst ->
                    System.arraycopy(lastSense, 0, dst, 0, minOf(dst.size, lastSense.size))
                }
                pendingInPos = 0
                phase = Phase.DATA_IN
            }
            Scsi.READ_CAPACITY_10 -> {
                val resp = ByteArray(8)
                val out = ByteBuffer.wrap(resp).order(ByteOrder.BIG_ENDIAN)
                val cap10Lba = if (lastBlockAddress >= 0xffff_ffffL) 0xffff_ffffL else lastBlockAddress
                out.putInt(cap10Lba.toInt())
                out.putInt(reportedBlockSize)
                pendingIn = resp
                pendingInPos = 0
                phase = Phase.DATA_IN
            }
            Scsi.SERVICE_ACTION_IN_16 -> {
                val resp = ByteArray(32)
                val out = ByteBuffer.wrap(resp).order(ByteOrder.BIG_ENDIAN)
                out.putLong(lastBlockAddress)
                out.putInt(reportedBlockSize)
                pendingIn = resp
                pendingInPos = 0
                phase = Phase.DATA_IN
            }
            Scsi.READ_10 -> {
                val lba = readU32(cdb, 2)
                val count = readU16(cdb, 7)
                prepareRead(lba, count, dataLen)
            }
            Scsi.READ_16 -> {
                val lba = readS64(cdb, 2)
                val count = readU32(cdb, 10).toInt()
                prepareRead(lba, count, dataLen)
            }
            Scsi.WRITE_10 -> {
                val lba = readU32(cdb, 2)
                val count = readU16(cdb, 7)
                prepareWrite(lba, count, dataLen)
            }
            Scsi.WRITE_16 -> {
                val lba = readS64(cdb, 2)
                val count = readU32(cdb, 10).toInt()
                prepareWrite(lba, count, dataLen)
            }
            Scsi.SYNCHRONIZE_CACHE_10, Scsi.SYNCHRONIZE_CACHE_16 -> {
                flushCount++
                when {
                    unsupportedSyncCache -> {
                        setFixedSense(senseKey = 0x05, asc = 0x20, ascq = 0x00)
                        activeStatus = BulkOnlyConstants.CSW_STATUS_FAILED
                    }
                    failSyncCacheMediumError -> {
                        setFixedSense(senseKey = 0x03, asc = 0x11, ascq = 0x00)
                        activeStatus = BulkOnlyConstants.CSW_STATUS_FAILED
                    }
                }
                phase = Phase.CSW
            }
            else -> {
                setFixedSense(senseKey = 0x05, asc = 0x20, ascq = 0x00)
                activeStatus = BulkOnlyConstants.CSW_STATUS_FAILED
                phase = Phase.CSW
            }
        }
        return length
    }

    private fun prepareRead(lba: Long, blockCount: Int, dataLen: Int) {
        val out = ByteArray(dataLen)
        for (i in 0 until blockCount) {
            val block = getBlock(mapSector(lba + i.toLong()))
            System.arraycopy(block, 0, out, i * reportedBlockSize, reportedBlockSize)
        }
        pendingIn = out
        pendingInPos = 0
        phase = Phase.DATA_IN
    }

    private fun prepareWrite(lba: Long, blockCount: Int, dataLen: Int) {
        pendingWriteLba = lba
        pendingWriteBlocks = blockCount
        pendingOut = ByteArray(dataLen)
        pendingOutPos = 0
        phase = Phase.DATA_OUT
    }

    private fun commitWrite() {
        for (i in 0 until pendingWriteBlocks) {
            val slice = pendingOut.copyOfRange(i * reportedBlockSize, (i + 1) * reportedBlockSize)
            blocks[mapSector(pendingWriteLba + i.toLong())] = slice
        }
    }

    private fun setFixedSense(senseKey: Int, asc: Int, ascq: Int) {
        lastSense = ByteArray(18).apply {
            this[0] = 0x70
            this[2] = senseKey.toByte()
            this[12] = asc.toByte()
            this[13] = ascq.toByte()
        }
    }

    companion object {
        fun buildCsw(tag: Int, residue: Long, status: Int): ByteArray =
            ByteBuffer.allocate(BulkOnlyConstants.CSW_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(BulkOnlyConstants.CSW_SIGNATURE)
                .putInt(tag)
                .putInt(residue.toInt())
                .put(status.toByte())
                .array()

        private fun readU16(bytes: ByteArray, offset: Int): Int =
            ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

        private fun readU32(bytes: ByteArray, offset: Int): Long =
            ((bytes[offset].toLong() and 0xffL) shl 24) or
                ((bytes[offset + 1].toLong() and 0xffL) shl 16) or
                ((bytes[offset + 2].toLong() and 0xffL) shl 8) or
                (bytes[offset + 3].toLong() and 0xffL)

        private fun readS64(bytes: ByteArray, offset: Int): Long {
            var value = 0L
            for (i in 0 until 8) {
                value = (value shl 8) or (bytes[offset + i].toLong() and 0xffL)
            }
            return value
        }
    }
}
