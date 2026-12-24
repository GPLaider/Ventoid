package io.github.gplaider.libusboid

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

class BulkOnlyTransport(
    private val pipe: UsbBulkPipe,
    private val config: ScsiBlockDeviceConfig = ScsiBlockDeviceConfig(),
) {
    internal var readChunkBytes = config.maxInChunkBytes
    // The owner may consume this evidence only after a checked WRITE status.
    internal var fastestOutNs = 0L
        private set
    // BOT is synchronous and single-owner. Reuse framing storage across commands.
    private val cbwBuffer = ByteBuffer.allocate(BulkOnlyConstants.CBW_SIZE).order(ByteOrder.LITTLE_ENDIAN)
    private val cswBuffer = ByteBuffer.allocate(BulkOnlyConstants.CSW_SIZE).order(ByteOrder.LITTLE_ENDIAN)
    private val tag = AtomicInteger(1)
    private var faultedCause: Throwable? = null

    val isFaulted: Boolean
        get() = faultedCause != null

    /**
     * BOT open/reset sequence for flaky Android USB hosts (Samsung etc.):
     * mass-storage class reset + CLEAR_FEATURE(ENDPOINT_HALT) on both bulk pipes.
     * Zero-length controlTransfer results: only negative values are failures.
     */
    fun resetRecovery() {
        val empty = ByteArray(0)
        val resetResult = pipe.controlTransfer(
            BulkOnlyConstants.USB_DIR_OUT or
                BulkOnlyConstants.USB_TYPE_CLASS or
                BulkOnlyConstants.USB_RECIP_INTERFACE,
            BulkOnlyConstants.MASS_STORAGE_RESET,
            0,
            pipe.interfaceId,
            empty,
            0,
            config.timeoutMs,
        )
        requireZeroLengthControlOk(
            result = resetResult,
            step = "MASS_STORAGE_RESET",
            interfaceId = pipe.interfaceId,
        )
        clearHalt(pipe.inEndpointAddress)
        clearHalt(pipe.outEndpointAddress)
    }

    fun command(
        commandBlock: ByteArray,
        data: ByteArray?,
        dataLength: Int,
        dataIn: Boolean,
        dataOffset: Int = 0,
    ) = commandWithLimit(commandBlock, data, dataLength, dataIn, dataOffset, config.maxOutChunkBytes)

    internal fun commandWithLimit(
        commandBlock: ByteArray,
        data: ByteArray?,
        dataLength: Int,
        dataIn: Boolean,
        dataOffset: Int,
        outLimit: Int,
        readLimit: Int = readChunkBytes,
        probe: TransferPortions? = null,
        output: VerifiedOutput.Command? = null,
    ) {
        requireNotFaulted()
        if (output != null) {
            require(!dataIn && dataLength > 0 && probe != null &&
                (opcode(commandBlock) == Scsi.WRITE_10 || opcode(commandBlock) == Scsi.WRITE_16))
        }
        validateTransferArgs(commandBlock, data, dataOffset, dataLength)
        fastestOutNs = 0L

        try {
            val commandTag = tag.getAndIncrement()
            sendCbw(commandTag, commandBlock, dataLength, dataIn)

            if (dataLength > 0 && data != null) {
                val limit = when (opcode(commandBlock)) {
                    Scsi.READ_10, Scsi.READ_16 -> readLimit
                    else -> config.maxInChunkBytes
                }
                val transferred = transferData(dataIn, data, dataOffset, dataLength, limit, outLimit, probe, output = output)
                if (transferred != dataLength) {
                    attemptRecovery()
                    throw IOException("Bulk transfer failed: expected=$dataLength actual=$transferred")
                }
            }

            output?.finish()
            checkStatus(commandTag, commandBlock, dataLength)
        } catch (error: Throwable) {
            if (output != null) faultedCause = error
            if (dataIn && data != null && dataLength > 0) {
                data.fill(0, dataOffset, dataOffset + dataLength)
            }
            throw error
        }
    }

    internal fun compareQueued(
        commandBlock: ByteArray, queue: QueuedReadback, comparator: ReadbackComparator,
        expected: ByteArray, offset: Int, length: Int,
        nextPage: (() -> ReadbackPage)? = null,
    ): Int {
        requireNotFaulted()
        require(opcode(commandBlock) == Scsi.READ_10 || opcode(commandBlock) == Scsi.READ_16)
        if (nextPage == null) {
            validateTransferArgs(commandBlock, expected, offset, length)
        } else {
            require(length in 8388609..25165824)
            validateTransferArgs(commandBlock, expected, offset, ReadbackPage.SIZE)
        }
        val commandTag = tag.getAndIncrement()
        return try {
            sendCbw(commandTag, commandBlock, length, true)
            val difference = queue.compare(comparator, expected, offset, length, config.timeoutMs, cswBuffer.array(), nextPage)
            checkStatus(commandTag, commandBlock, length, statusReady = true)
            difference
        } catch (failure: Throwable) {
            // A failed header or complete but invalid status may already have
            // triggered BOT recovery. A successful reset cannot validate this
            // read. No additional USB I/O here, even if requests are pending.
            faultedCause = failure
            runCatching { queue.close() }
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            throw failure
        }
    }

    private fun checkStatus(
        commandTag: Int, commandBlock: ByteArray, dataLength: Int, statusReady: Boolean = false,
    ) {
        val csw = if (statusReady) parseCsw(commandTag) else readCsw(commandTag)
        val commandName = Scsi.commandName(commandBlock)
        when (csw.status) {
            BulkOnlyConstants.CSW_STATUS_PASSED -> {
                if (csw.residue != 0L) {
                    attemptRecovery()
                    throw IOException(
                        BulkOnlyValidation.cswPassedWithUnexpectedResidueMessage(
                            commandName = commandName,
                            status = csw.status,
                            residue = csw.residue,
                            dataLength = dataLength,
                        ),
                    )
                }
            }
            BulkOnlyConstants.CSW_STATUS_FAILED -> {
                val sense = if (opcode(commandBlock) == Scsi.REQUEST_SENSE) {
                    null
                } else {
                    requestSenseOrNull()
                }
                throw ScsiCommandException(commandName, csw.status, csw.residue, sense)
            }
            BulkOnlyConstants.CSW_STATUS_PHASE_ERROR -> {
                attemptRecovery()
                // Sense read after a transport reset cannot qualify the failed
                // command. End the exchange here, including on successful reset.
                throw ScsiCommandException(commandName, csw.status, csw.residue, null)
            }
            else -> {
                attemptRecovery()
                throw IOException("Invalid CSW status: command=$commandName status=${csw.status}")
            }
        }
    }

    /**
     * Low-level BOT transfer for diagnostic/pass-through commands (SAT, NVMe
     * bridges, INQUIRY, VERIFY). Returns CSW status, actual transferred bytes,
     * and full 32-byte sense data (so SAT ATA Return Descriptors are preserved)
     * without throwing on CHECK CONDITION or non-zero residue.
     */
    fun rawCommand(
        commandBlock: ByteArray,
        data: ByteArray?,
        dataLength: Int,
        dataIn: Boolean,
        dataOffset: Int = 0,
    ): ScsiTransferResult {
        requireNotFaulted()
        validateTransferArgs(commandBlock, data, dataOffset, dataLength)

        val commandTag = tag.getAndIncrement()
        sendCbw(commandTag, commandBlock, dataLength, dataIn)

        var transferred = 0
        if (dataLength > 0 && data != null) {
            val result = transferData(dataIn, data, dataOffset, dataLength)
            if (result < 0) {
                // Endpoint may have stalled on unsupported pass-through opcode; clear halt before reading CSW.
                val address = if (dataIn) pipe.inEndpointAddress else pipe.outEndpointAddress
                runCatching { clearHalt(address) }
            } else {
                transferred = result
            }
        }

        val csw = readCsw(commandTag)
        if (csw.status == BulkOnlyConstants.CSW_STATUS_PHASE_ERROR) {
            attemptRecovery()
        } else if (csw.status != BulkOnlyConstants.CSW_STATUS_PASSED &&
            csw.status != BulkOnlyConstants.CSW_STATUS_FAILED
        ) {
            attemptRecovery()
            throw IOException("Invalid CSW status: status=${csw.status}")
        }

        val senseBytes = if (!isFaulted &&
            csw.status == BulkOnlyConstants.CSW_STATUS_FAILED &&
            opcode(commandBlock) != Scsi.REQUEST_SENSE
        ) {
            requestRawSenseOrNull(32)
        } else {
            null
        }
        return ScsiTransferResult(
            cswStatus = csw.status,
            residue = csw.residue,
            bytesTransferred = transferred,
            senseBytes = senseBytes,
        )
    }

    private fun requireNotFaulted() {
        val cause = faultedCause ?: return
        throw TransportFaultedException(
            "USB BOT transport is faulted. Close and reopen the device.",
            cause,
        )
    }

    // An adapter may throw instead of returning a negative count. The device may
    // still be in its data or status phase. Reset the transport, never replay I/O.
    private inline fun <T> transferStep(operation: () -> T): T {
        try {
            return operation()
        } catch (failure: Throwable) {
            if (failure is Exception) {
                attemptRecovery()
                if (failure is InterruptedException) Thread.currentThread().interrupt()
            } else {
                // An adapter Error may leave the pipe mid-transfer. Avoid
                // further USB operations and preserve the original failure.
                faultedCause = failure
            }
            throw failure
        }
    }

    private fun attemptRecovery() {
        try {
            resetRecovery()
        } catch (recoveryError: Throwable) {
            if (faultedCause == null) {
                faultedCause = recoveryError
            }
        }
    }

    private fun validateTransferArgs(
        commandBlock: ByteArray,
        data: ByteArray?,
        dataOffset: Int,
        dataLength: Int,
    ) {
        require(commandBlock.size in 1..16) {
            "SCSI command block length must be in 1..16, got ${commandBlock.size}"
        }
        require(dataLength >= 0) { "dataLength must be non-negative: $dataLength" }
        require(dataLength == 0 || data != null) { "data buffer required when dataLength > 0" }
        if (data != null) {
            require(dataOffset >= 0 && dataOffset <= data.size && dataLength <= data.size - dataOffset) {
                "Invalid buffer slice: offset=$dataOffset length=$dataLength size=${data.size}"
            }
        }
    }

    private fun sendCbw(commandTag: Int, commandBlock: ByteArray, dataLength: Int, dataIn: Boolean) {
        val buffer = cbwBuffer
        buffer.clear()
        buffer.putInt(BulkOnlyConstants.CBW_SIGNATURE)
        buffer.putInt(commandTag)
        buffer.putInt(dataLength)
        buffer.put(if (dataIn) BulkOnlyConstants.FLAG_IN.toByte() else BulkOnlyConstants.FLAG_OUT.toByte())
        buffer.put(config.lun)
        buffer.put(commandBlock.size.toByte())
        buffer.put(commandBlock)
        while (buffer.position() < BulkOnlyConstants.CBW_SIZE) buffer.put(0)

        val bytes = buffer.array()
        val transferred = transferStep { pipe.bulkOut(bytes, 0, bytes.size, config.timeoutMs) }
        if (transferred != bytes.size) {
            attemptRecovery()
            throw IOException("CBW transfer failed: expected=${bytes.size} actual=$transferred")
        }
    }

    private fun readCsw(expectedTag: Int): CswResult {
        val bytes = cswBuffer.array()
        var transferred = transferStep { pipe.bulkIn(bytes, 0, bytes.size, config.timeoutMs) }
        if (transferred < 0) {
            // Only a transport error permits another receive. Any non-negative
            // count other than 13 is a malformed completion, even if zero.
            // Does not re-issue the original SCSI WRITE/READ.
            transferStep {
                clearHalt(pipe.inEndpointAddress)
                config.sleeper.sleep(config.cswRetryDelayMs)
            }
            transferred = transferStep { pipe.bulkIn(bytes, 0, bytes.size, config.timeoutMs) }
        }
        if (transferred != bytes.size) {
            attemptRecovery()
            throw IOException("CSW transfer failed: expected=${bytes.size} actual=$transferred")
        }

        return parseCsw(expectedTag)
    }

    private fun parseCsw(expectedTag: Int): CswResult {
        val buffer = cswBuffer
        buffer.clear()
        val signature = buffer.int
        val receivedTag = buffer.int
        val residueBits = buffer.int
        val residue = BulkOnlyValidation.parseCswResidueUnsigned(residueBits)
        val status = buffer.get().toInt() and 0xff

        if (signature != BulkOnlyConstants.CSW_SIGNATURE) {
            attemptRecovery()
            throw IOException("Invalid CSW signature")
        }
        if (receivedTag != expectedTag) {
            attemptRecovery()
            throw IOException("Mismatched CSW tag")
        }

        return CswResult(residue, status)
    }

    private fun transferData(
        dataIn: Boolean,
        data: ByteArray,
        dataOffset: Int,
        dataLength: Int,
        inLimit: Int = config.maxInChunkBytes,
        outLimit: Int = config.maxOutChunkBytes,
        probe: TransferPortions? = null,
        variableLengthIn: Boolean = false,
        output: VerifiedOutput.Command? = null,
    ): Int {
        // Align OUT chunks to wMaxPacketSize; many Android hosts stall on odd bulk OUT sizes.
        val maxPacket = max(if (dataIn) pipe.inMaxPacketSize else pipe.outMaxPacketSize, 64)
        val preferredChunk = if (dataIn) {
            inLimit
        } else {
            max(maxPacket, outLimit)
        }
        // One slow portion, a delayed CSW or one stalled CBW is not a sustained slowdown.
        val measure = !dataIn && probe == null && dataLength == 2097152 &&
            preferredChunk in 65536..1048576 && dataLength % preferredChunk == 0 &&
            preferredChunk % maxPacket == 0
        var minimumNs = Long.MAX_VALUE
        var total = 0
        while (total < dataLength) {
            var chunk = min(probe?.requestBytes ?: preferredChunk, dataLength - total)
            val remainingAfter = dataLength - total - chunk
            if (!dataIn && remainingAfter > 0 && chunk % maxPacket != 0) {
                chunk -= chunk % maxPacket
                if (chunk == 0) chunk = min(maxPacket, dataLength - total)
            }
            val started = if (probe != null || measure) System.nanoTime() else 0L
            val transferred = if (dataIn) {
                transferStep { pipe.bulkIn(data, dataOffset + total, chunk, config.timeoutMs) }
            } else if (output != null) {
                output.send(data, dataOffset + total, chunk, config.timeoutMs)
            } else {
                transferStep { pipe.bulkOut(data, dataOffset + total, chunk, config.timeoutMs) }
            }
            // Terminate immediately on error (< 0) or zero progress (== 0) to guarantee finite completion.
            if (transferred <= 0) return if (total == 0) transferred else total
            // Never continue after a short OUT or an impossible byte count.
            if (transferred > chunk) {
                attemptRecovery()
                throw IOException("Bulk transfer exceeded request: expected=$chunk actual=$transferred")
            }
            // A short REQUEST SENSE ends its variable-length data phase. The CSW follows.
            if ((!dataIn || variableLengthIn) && transferred < chunk) return total + transferred
            // A short tuned read might be followed by the CSW. Never consume it as data.
            if (dataIn && inLimit > config.maxInChunkBytes && transferred != chunk) {
                attemptRecovery()
                throw IOException("Unexpected tuned read size: expected=$chunk actual=$transferred")
            }
            if (measure) minimumNs = minOf(minimumNs, System.nanoTime() - started)
            probe?.transferred(transferred, System.nanoTime() - started)
            total += transferred
        }
        if (measure) fastestOutNs = minimumNs
        return total
    }

    private fun requestSenseOrNull(): ScsiSense? {
        val raw = requestRawSenseOrNull(18) ?: return null
        val sense = ScsiSense.parse(raw)
        val minimum = when (sense.responseCode) {
            0x70, 0x71 -> 14
            0x72, 0x73 -> 8
            else -> return null
        }
        return sense.takeIf { raw.size >= minimum }
    }

    private fun requestRawSenseOrNull(allocationLength: Int): ByteArray? {
        val senseBytes = ByteArray(allocationLength)
        val commandTag = tag.getAndIncrement()
        return try {
            sendCbw(commandTag, Scsi.requestSense(senseBytes.size), senseBytes.size, dataIn = true)
            val transferred = transferData(dataIn = true, senseBytes, 0, senseBytes.size, variableLengthIn = true)
            val csw = readCsw(commandTag)
            if (transferred <= 0 || csw.status != BulkOnlyConstants.CSW_STATUS_PASSED ||
                csw.residue != (allocationLength - transferred).toLong()
            ) {
                null
            } else {
                senseBytes.copyOf(transferred)
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun clearHalt(endpointAddress: Int) {
        val empty = ByteArray(0)
        val result = pipe.controlTransfer(
            BulkOnlyConstants.USB_DIR_OUT or
                BulkOnlyConstants.USB_TYPE_STANDARD or
                BulkOnlyConstants.USB_RECIP_ENDPOINT,
            BulkOnlyConstants.USB_REQ_CLEAR_FEATURE,
            BulkOnlyConstants.USB_FEATURE_ENDPOINT_HALT,
            endpointAddress,
            empty,
            0,
            config.timeoutMs,
        )
        requireZeroLengthControlOk(
            result = result,
            step = "CLEAR_FEATURE(ENDPOINT_HALT)",
            endpointAddress = endpointAddress,
        )
    }

    private fun opcode(commandBlock: ByteArray): Int =
        commandBlock.firstOrNull()?.toInt()?.and(0xff) ?: -1

    private data class CswResult(
        val residue: Long,
        val status: Int,
    )
}
