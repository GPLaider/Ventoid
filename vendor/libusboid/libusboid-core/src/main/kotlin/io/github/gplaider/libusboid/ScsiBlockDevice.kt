package io.github.gplaider.libusboid

import java.io.Closeable
import java.io.IOException
import java.nio.channels.FileChannel
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ScsiBlockDevice(
    private val pipe: UsbBulkPipe,
    private val config: ScsiBlockDeviceConfig = ScsiBlockDeviceConfig(),
) : SeekableBlockDevice, ScsiPassthrough {
    private val transport = BulkOnlyTransport(pipe, config)
    private var readbackWindow: ReadbackWindow? = null
    private var streamWindow: AdaptiveWriteWindow? = null
    private var streamLimit = 0
    private var batchWindow: AdaptiveWriteWindow? = null
    private var writeWindow: AdaptiveWriteWindow? = null
    private var initialized = false
    private var calibrated = false
    private var closed = false
    private var claimed = false
    private var uncertainWriteCause: Throwable? = null
    private var lastBlockAddress = 0L
    private var use16ByteCommands = false
    private var preferSync10 = false

    override var positionBytes: Long = 0L
        private set

    override var blockSize: Int = BulkOnlyConstants.MIN_BLOCK_SIZE
        private set

    override var blockCount: Long = 0L
        private set

    override var sizeBytes: Long = 0L
        private set

    val isFaulted: Boolean
        get() = uncertainWriteCause != null || transport.isFaulted

    /** Selected logical unit, including on qualified streams. */
    val logicalUnit: Int get() = config.lun.toInt()

    companion object {
        /**
         * Claim a dedicated pipe and query GET_MAX_LUN without sending SCSI commands.
         * Always closes the pipe. Null means no usable response, common on single-LUN devices.
         */
        fun probeMaxLun(pipe: UsbBulkPipe): Int? = ScsiBlockDevice(pipe).use {
            it.claimBotInterface()
            it.reportedMaxLun()
        }
    }

    private fun claimBotInterface() {
        if (!pipe.claimInterface(true)) {
            throw IOException(
                "Failed to claim USB interface for ${pipe.label} " +
                    "(interfaceId=${pipe.interfaceId})",
            )
        }
        claimed = true
        // Explicit BOT alternate-setting select (docs/USB_BOT_COMPATIBILITY.md).
        // Return value is not discarded: hard-fail for non-zero alt; best-effort for alt 0
        // after successful claim of the same interface (default BOT setting already claimed).
        val alternateSetting = pipe.alternateSetting
        val setInterfaceOk = pipe.setInterface()
        if (!setInterfaceOk && BulkOnlyValidation.setInterfaceFailureIsHard(alternateSetting)) {
            throw IOException(
                BulkOnlyValidation.setInterfaceHardFailureMessage(
                    alternateSetting = alternateSetting,
                    interfaceId = pipe.interfaceId,
                ),
            )
        }
    }

    private fun reportedMaxLun(): Int? {
        val response = byteArrayOf(0xff.toByte())
        val count = pipe.controlTransfer(
            BulkOnlyConstants.USB_DIR_IN or BulkOnlyConstants.USB_TYPE_CLASS or BulkOnlyConstants.USB_RECIP_INTERFACE,
            BulkOnlyConstants.GET_MAX_LUN, 0, pipe.interfaceId, response, 1, config.timeoutMs,
        )
        if (count <= 0) return null
        val max = response[0].toInt() and 0xff
        if (count != 1 || max > 15) throw IOException("Invalid GET_MAX_LUN response: length=$count max=$max")
        return max
    }

    fun init() {
        check(!closed) { "ScsiBlockDevice is closed" }
        check(!initialized) { "ScsiBlockDevice is already initialized" }

        try {
            claimBotInterface()
            if (config.lun.toInt() != 0) {
                val max = reportedMaxLun() ?: throw IOException("Cannot confirm nonzero LUN ${config.lun}")
                if (config.lun > max) throw IOException("LUN ${config.lun} exceeds reported maximum $max")
            }
            val probeFirst = config.probeBeforeReset &&
                pipe.alternateSetting == 0 &&
                config.lun.toInt() == 0
            if (!probeFirst) transport.resetRecovery()
            waitUntilReady()

            val capacity = ByteArray(8)
            transport.command(Scsi.readCapacity10(), capacity, capacity.size, dataIn = true)
            val parsed = ByteBuffer.wrap(capacity).order(ByteOrder.BIG_ENDIAN)
            val lastBlockAddress10 = parsed.int.toLong() and 0xffff_ffffL
            val blockSize10 = parsed.int

            if (lastBlockAddress10 == 0xffff_ffffL) {
                readCapacity16()
            } else {
                val computedSize = BulkOnlyValidation.checkedCapacityBytes(lastBlockAddress10, blockSize10)
                lastBlockAddress = lastBlockAddress10
                blockSize = blockSize10
                blockCount = BulkOnlyValidation.checkedBlockCount(lastBlockAddress10)
                use16ByteCommands = false
                sizeBytes = computedSize
            }
            initialized = true
        } catch (error: Throwable) {
            close()
            if (error is ScsiCommandException && error.isMissingMedium()) {
                throw MediumNotPresentException(logicalUnit, error)
            }
            throw error
        }
    }

    private fun ScsiCommandException.isMissingMedium(): Boolean {
        val details = sense ?: return false
        return status == BulkOnlyConstants.CSW_STATUS_FAILED &&
            (details.responseCode == 0x70 || details.responseCode == 0x72) &&
            details.senseKey == 2 && details.additionalSenseCode == 0x3a &&
            details.additionalSenseQualifier in 0..4
    }

    /** Current session limit for READ(10/16). Does not affect writes or pass-through. */
    val readChunkBytes: Int get() = transport.readChunkBytes

    /**
     * Opt-in, single-owner calibration on stable media. Does not move the cursor.
     * Starts at the default 16 KiB. Stop and close on any probe failure.
     * Run on a worker thread before starting a long sequential read.
     */
    fun tuneReads(): Int = tuneReads(System::nanoTime)

    internal fun tuneReads(clock: () -> Long): Int {
        requireReadyForIo()
        if (calibrated) return readChunkBytes
        val base = 16 * 1024
        require(config.maxInChunkBytes == base) { "Cannot replace a custom IN limit" }
        val limit = (pipe as? BulkReadLimit)?.maxReadRequestBytes ?: 128 * 1024
        val sampleBytes = minOf(sizeBytes, config.maxReadBlocksPerCommand.toLong() * blockSize,
            128L * 1024).toInt()
        val sizes = intArrayOf(base, 64 * 1024, 128 * 1024).filter {
            it <= sampleBytes && it <= limit && it % pipe.inMaxPacketSize.coerceAtLeast(1) == 0
        }
        if (sizes.size < 2 || sizes.first() != base) return readChunkBytes

        val reference = ByteArray(sampleBytes)
        val scratch = ByteArray(sampleBytes)
        val timings = Array(sizes.size) { LongArray(3) }
        transport.readChunkBytes = base
        try {
            readBlocks(0, reference)
            // Rotate the order so the same size does not always get the warmest cache.
            repeat(3) { round ->
                for (step in sizes.indices) {
                    val index = (step + round) % sizes.size
                    transport.readChunkBytes = sizes[index]
                    scratch.fill(0)
                    val start = clock()
                    readBlocks(0, scratch)
                    timings[index][round] = clock() - start
                    if (!reference.contentEquals(scratch)) {
                        throw IOException("Read calibration mismatch at ${sizes[index]} bytes")
                    }
                }
            }
        } catch (failure: Throwable) {
            transport.readChunkBytes = base
            close()
            throw failure
        }
        // Prefer smaller requests unless the median latency falls by at least 10%.
        var best = 0
        for (index in sizes.indices) {
            timings[index].sort()
            if (timings[index][1] < timings[best][1] * 0.90) best = index
        }
        transport.readChunkBytes = sizes[best]
        calibrated = true
        return readChunkBytes
    }

    /**
     * Compare BULK IN sizes on stable media without writing or changing this session's limits.
     * Use a dedicated handle. Each round checks one region against a conservative reference.
     * A failed or cancelled probe closes the handle. This cannot qualify writes.
     */
    fun compareReadRequests(
        maxRequestBytes: Int,
        beforeRead: (requestBytes: Int, completed: Int, total: Int) -> Unit = { _, _, _ -> },
    ): List<ReadMeasurement> {
        requireReadyForIo()
        require(config.maxInChunkBytes == 16384) { "Read check requires the default IN limit" }
        val cap = (pipe as? BulkReadLimit)?.maxReadRequestBytes ?: 16384
        require(maxRequestBytes <= cap) { "Request exceeds the transport limit" }
        val span = minOf(sizeBytes, 2097152L, config.maxReadBlocksPerCommand.toLong() * blockSize).toInt()
        return try {
            compareStableRegions(blockSize, blockCount, span, maxRequestBytes, pipe.inMaxPacketSize, beforeRead) {
                lba, buffer, offset, length, request ->
                val blocks = length / blockSize
                validateLbaRange(lba, blocks)
                transport.commandWithLimit(
                    readCommand(lba, blocks), buffer, length, true, offset, config.maxOutChunkBytes, request,
                )
            }
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    /**
     * Compare synchronous and queued readback at this grouped stream's request size.
     * Use a dedicated handle on stable media. No writes, cache flushes or seeks.
     * The first pair warms up both paths. Each measured pair uses the same LBA.
     */
    fun compareReadbackPaths(
        beforeRead: (path: ReadbackPath, completed: Int, total: Int) -> Unit = { _, _, _ -> },
    ): ReadbackTiming {
        requireReadyForIo()
        check(groupedStream && readChunkBytes == 16384) { "Open a dedicated grouped stream for this test" }
        require(sizeBytes >= 2097152 && pipe.inMaxPacketSize > 0 && 16384 % pipe.inMaxPacketSize == 0)
        try {
            if (!enableQueuedReadback()) throw IOException("Queued USB reads unavailable")
            return measureReadbackPaths(streamLimit, beforeRead)
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    override fun seek(byteOffset: Long) {
        requireReadyForIo()
        require(byteOffset >= 0L) { "byteOffset must be non-negative: $byteOffset" }
        require(byteOffset % blockSize == 0L) {
            "USB SCSI seeks must be block-aligned. offset=$byteOffset blockSize=$blockSize"
        }
        positionBytes = byteOffset
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        requireReadyForIo()
        validateSlice(buffer, offset, length, "Reads")
        if (length == 0) return 0
        val lba = currentLba()
        val read = readBlocks(lba, buffer, offset, length)
        positionBytes += read.toLong()
        return read
    }

    override fun readBlocks(lba: Long, buffer: ByteArray, offset: Int, length: Int): Int =
        readRange(lba, buffer, offset, length, readChunkBytes, config.maxReadBlocksPerCommand)

    /**
     * Read for an independent second comparison. Reuses only explicit stream limits or
     * completed readback calibration. The caller compares bytes and owns the cursor.
     */
    fun readForVerification(lba: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        requireReadyForIo()
        val selected = readbackWindow?.takeUnless { it.measuring }?.requestBytes
        val limit = when {
            streamLimit > 0 -> streamLimit
            selected != null -> selected
            else -> readChunkBytes
        }
        val maxCommandBytes = when {
            groupedStream -> 2097152
            streamLimit > 0 -> streamLimit
            else -> 1048576
        }
        return readRange(lba, buffer, offset, length, limit, minOf(config.maxReadBlocksPerCommand, maxCommandBytes / blockSize))
    }

    /** Direct high-LBA observations only: verification ranges with 64 KiB IN portions. */
    internal fun readDirectObservation(lba: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        val maxCommandBytes = if (groupedStream) 2097152 else 1048576
        return readRange(lba, buffer, offset, length, 65536,
            minOf(config.maxReadBlocksPerCommand, maxCommandBytes / blockSize))
    }

    private fun readRange(lba: Long, buffer: ByteArray, offset: Int, length: Int, limit: Int, maxBlocks: Int): Int {
        requireReadyForIo()
        validateSlice(buffer, offset, length, "Reads")
        if (length == 0) return 0
        val totalBlocks = length / blockSize
        validateLbaRange(lba, totalBlocks)

        try {
            readChunked(lba, buffer, offset, totalBlocks, limit, maxBlocks)
        } catch (error: Throwable) {
            // A successful prefix is not a complete result. Invalidate the entire caller slice.
            buffer.fill(0, offset, offset + length)
            throw error
        }
        return length
    }

    private fun readChunked(lba: Long, buffer: ByteArray, offset: Int, totalBlocks: Int, limit: Int, maxBlocks: Int) {
        var currentLba = lba
        var remainingBlocks = totalBlocks
        var destOffset = offset
        while (remainingBlocks > 0) {
            val chunkBlocks = minOf(maxBlocks, remainingBlocks)
            val chunkBytes = chunkBlocks * blockSize
            transport.commandWithLimit(
                commandBlock = readCommand(currentLba, chunkBlocks),
                data = buffer,
                dataLength = chunkBytes,
                dataIn = true,
                dataOffset = destOffset,
                outLimit = config.maxOutChunkBytes,
                readLimit = limit,
            )
            currentLba += chunkBlocks.toLong()
            destOffset += chunkBytes
            remainingBlocks -= chunkBlocks
        }
    }

    /**
     * Stream a bounded block range without issuing a SCSI command per small sink write.
     * Does not seek, close or flush the sink. Only completed batches reach it.
     */
    fun readTo(sink: OutputStream, lba: Long, blocks: Long): Long {
        requireReadyForIo()
        require(lba in 0..blockCount && blocks in 0..(blockCount - lba)) { "Invalid range" }
        if (blocks == 0L) return 0
        val batch = minOf(blocks, config.maxReadBlocksPerCommand.toLong(), 1048576L / blockSize).toInt()
        val buffer = ByteArray(batch * blockSize)
        var done = 0L
        while (done < blocks) {
            val count = minOf(batch.toLong(), blocks - done).toInt()
            val bytes = count * blockSize
            readBlocks(lba + done, buffer, 0, bytes)
            sink.write(buffer, 0, bytes)
            done += count
        }
        return done * blockSize
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        requireReadyForIo()
        requireWritable()
        validateSlice(buffer, offset, length, "Writes")
        if (length == 0) return
        val totalBlocks = length / blockSize
        val startLba = currentLba()
        validateLbaRange(startLba, totalBlocks)

        writeChunked(
            startLba = startLba,
            buffer = buffer,
            offset = offset,
            totalBlocks = totalBlocks,
            advanceCursor = true,
        )
    }

    override fun writeBlocks(lba: Long, buffer: ByteArray, offset: Int, length: Int) {
        requireReadyForIo()
        requireWritable()
        validateSlice(buffer, offset, length, "Writes")
        if (length == 0) return
        val totalBlocks = length / blockSize
        validateLbaRange(lba, totalBlocks)

        writeChunked(
            startLba = lba,
            buffer = buffer,
            offset = offset,
            totalBlocks = totalBlocks,
            advanceCursor = false,
        )
    }

    /**
     * Destructive sequential write with strict cache flush and full readback.
     * The optional larger command window applies here only. Never retry on failure.
     * Keep the source immutable until this call completes. Does not move the cursor.
     */
    fun writeVerified(
        lba: Long,
        buffer: ByteArray,
        offset: Int = 0,
        length: Int = buffer.size - offset,
        batchWrites: Boolean = false,
    ) {
        verifiedTransfer(lba, buffer, offset, length, batchWrites, null)
    }

    /** Current adaptive OUT request limit. Ordinary writes retain their configured limit. */
    val adaptiveOutBytes: Int get() = writeWindow?.requestBytes ?: config.maxOutChunkBytes

    /**
     * Opt-in destructive transfer. No synthetic probe writes, no automatic replay.
     * Start small and adjust only future writes in this session. Keep the source immutable.
     */
    fun writeAdaptiveVerified(
        lba: Long,
        buffer: ByteArray,
        offset: Int = 0,
        length: Int = buffer.size - offset,
    ) {
        adaptiveTransfer(lba, buffer, offset, length, false)
    }

    /** Current OUT ceiling for [writeAdaptiveBatchedVerified] only. */
    val adaptiveBatchOutBytes: Int get() = batchWindow?.requestBytes ?: config.maxOutChunkBytes

    /**
     * Opt in only on targets supporting 256 KiB SCSI writes. Bulk OUT stays at most
     * 64 KiB. An uncertain completion can cover the entire 256 KiB command.
     * Keep the source immutable until the flush and full readback complete.
     */
    fun writeAdaptiveBatchedVerified(
        lba: Long,
        buffer: ByteArray,
        offset: Int = 0,
        length: Int = buffer.size - offset,
    ) {
        adaptiveTransfer(lba, buffer, offset, length, true)
    }

    private fun adaptiveTransfer(lba: Long, buffer: ByteArray, offset: Int, length: Int, batched: Boolean) {
        verifiedTransfer(lba, buffer, offset, length, false, adaptivePolicy(batched))
    }

    private fun adaptivePolicy(batched: Boolean): AdaptiveWriteWindow {
        requireReadyForIo()
        require(config.maxOutChunkBytes == 4096 && config.maxWriteBlocksPerCommand == 8) {
            "Adaptive writes cannot replace custom write limits"
        }
        val limit = (pipe as? BulkWriteLimit)?.maxWriteRequestBytes ?: 65536
        return if (batched) {
            batchWindow ?: AdaptiveWriteWindow(blockSize, limit, true).also { batchWindow = it }
        } else {
            writeWindow ?: AdaptiveWriteWindow(blockSize, limit).also { writeWindow = it }
        }
    }

    /**
     * Opt into session-local IN calibration during verified writes. No extra reads.
     * A failed readback faults the session. Ordinary reads retain their own limit.
     */
    fun enableAdaptiveReadback() {
        requireReadyForIo()
        require(config.maxInChunkBytes == 16384) { "Cannot replace a custom IN limit" }
        check(streamLimit == 0) { "Qualified streaming uses a fixed readback request size" }
        if (readbackWindow != null) return
        val cap = (pipe as? BulkReadLimit)?.maxReadRequestBytes ?: 131072
        val maxBytes = minOf(config.maxReadBlocksPerCommand, 1048576 / blockSize) * blockSize
        readbackWindow = ReadbackWindow(cap, maxBytes, pipe.inMaxPacketSize)
    }

    val readbackChunkBytes: Int get() = readbackWindow?.requestBytes ?: readChunkBytes

    /**
     * Opt in only after independently validating both directions and SCSI commands
     * up to [bytes] on this connection. A lost status can leave that whole range
     * uncertain. Applies to writeVerifiedFrom only, without changing ordinary I/O.
     */
    fun enableQualifiedStreaming(bytes: Int) = configureStream(bytes, false)

    private var groupedStream = false
    var verifiedWriteLimitBytes: Int = 2097152
        private set
    private var queue: QueuedReadback? = null

    /** Only the read-only comparison API can use an extended command. */
    var comparisonLimitBytes: Int = 2097152
        private set

    /**
     * Opt in on a dedicated, qualified stream. USB request size, WRITE length,
     * immediate readback and cache synchronization retain their original limits.
     */
    fun enableExtendedReadback() {
        requireReadyForIo()
        check(groupedStream && queue != null) { "Extended comparison needs a queued stream" }
        require(8388608 % blockSize == 0 && config.maxReadBlocksPerCommand >= 8388608 / blockSize)
        require(sizeBytes >= 8388608L)
        comparisonLimitBytes = 8388608
    }

    /**
     * Allow multiple queued bulk IN portions of one READ for exact comparisons.
     * Call on a dedicated grouped handle before the first transfer. Unsupported
     * adapters keep synchronous reads. An error after submission retires the handle.
     * With [adaptive], only checked 2 MiB batches can change subsequent IN sizes.
     */
    @JvmOverloads
    fun enableQueuedReadback(adaptive: Boolean = false): Boolean =
        openQueuedReadback(adaptive, streamLimit)

    private fun openQueuedReadback(adaptive: Boolean, readBytes: Int): Boolean {
        requireReadyForIo()
        check(groupedStream) { "Queued reads require a qualified grouped stream" }
        queue?.let {
            check(it.adaptive == adaptive) { "Reopen to change the queue policy" }
            return true
        }
        if (adaptive) require(pipe.inMaxPacketSize > 0 && 16384 % pipe.inMaxPacketSize == 0)
        val provider = pipe as? BulkReadQueueProvider ?: return false
        val requests = provider.openReadQueue(readBytes) ?: return false
        try {
            queue = QueuedReadback(requests, readBytes, adaptive)
            batchScratch = null
            return true
        } catch (error: Throwable) {
            runCatching { requests.close() }
            throw error
        }
    }

    /**
     * Compare an aligned range without moving the disk cursor. The normal
     * 2 MiB limit can be raised explicitly for queued read-only comparison.
     * Return the first relative differing byte, or -1 after a checked match.
     * Never write to the device or mutate the expected data.
     * A queued command failure permanently retires this handle, even if a
     * transport reset succeeds. A validated mismatch is a comparison result.
     */
    fun compareVerifiedBatch(lba: Long, expected: ByteArray, offset: Int, length: Int): Int {
        requireReadyForIo()
        validateSlice(expected, offset, length, "Compare")
        require(length in 1..comparisonLimitBytes)
        validateLbaRange(lba, length / blockSize)
        val comparator = readbackComparator ?: ReadbackComparator().also { readbackComparator = it }
        val active = queue
        if (active != null) {
            // Compare timings only for exact multiples of the training window.
            // A short tail must never bias the next decision.
            val measure = active.adaptive && length % 2097152 == 0
            val start = if (measure) System.nanoTime() else 0L
            val bad = transport.compareQueued(readCommand(lba, length / blockSize), active,
                comparator, expected, offset, length)
            if (measure && bad < 0) {
                active.verified((System.nanoTime() - start) / (length / 2097152))
            }
            return bad
        }
        val scratch = batchBuffer()
        var done = 0
        while (done < length) {
            val count = minOf(length - done, scratch.size)
            readForVerification(lba + done / blockSize, scratch, 0, count)
            val bad = comparator.mismatch(expected, offset + done, scratch, 0, count)
            if (bad >= 0) return done + bad
            done += count
        }
        return -1
    }

    /** Opt in only after qualifying 2 MiB SCSI commands and the specified USB request limit. */
    fun enableGroupedStreaming(requestBytes: Int) = configureStream(requestBytes, true)

    /**
     * Explicitly choose the maximum range between a checked WRITE, a full sync
     * and immediate comparison. Requires a dedicated connection, queued reads
     * and separate qualification of the larger command on this exact device.
     * No USB OUT is ever queued. Failure can leave the entire batch uncertain.
     */
    fun enableLargeVerifiedWrites(requestBytes: Int, batchBytes: Int) =
        enableLargeVerifiedWrites(requestBytes, batchBytes, requestBytes)

    /** Lab-only independent IN ceiling. This never increases the OUT ceiling. */
    fun enableLargeVerifiedWrites(requestBytes: Int, batchBytes: Int, readBytes: Int) =
        openLarge(requestBytes, batchBytes, readBytes, requestBytes)

    /** Internal policy tests may drive a synchronous fake with the same upper bounds. */
    internal fun enableWideOutput(outputBytes: Int, readBytes: Int) {
        require(outputBytes in listOf(2097152,4194304))
        require(pipe is BulkWriteLimit && pipe.maxWriteRequestBytes >= outputBytes)
        openLarge(1048576, 8388608, readBytes, outputBytes)
    }

    private var verifiedOutput: VerifiedOutput? = null
    private var readOnlyPages = false

    /**
     * Exercise the long read path without allocating an OUT request or enabling
     * any WRITE. This permanently disables writes and passthrough on this handle.
     */
    fun enablePagedReadOnly() {
        requireReadyForIo()
        require(pipe is BulkReadLimit && pipe.maxReadRequestBytes >= 2097152)
        require(blockSize == 512 || blockSize == 4096)
        require(sizeBytes >= 25165824 && config.maxReadBlocksPerCommand >= 25165824 / blockSize)
        check(streamWindow == null) { "Read-only comparison requires a fresh dedicated handle" }
        readOnlyPages = true
        try {
            configureStream(1048576, true)
            check(openQueuedReadback(adaptive = true, readBytes = 2097152)) { "USB IN requests unavailable" }
            checkNotNull(queue).enableLongWindow()
            // The Direct read-only probe exercises responsive sizing without any OUT data
            // endpoint or timing carried over into a write session.
            checkNotNull(queue).enableResponsiveRead()
            comparisonLimitBytes = 25165824
        } catch (error: Throwable) {
            runCatching { close() }
            throw error
        }
    }

    /**
     * Check a 24 MiB prefix three times without writing. First take ordinary
     * synchronous 2 MiB references. Then check three 8 MiB READs and one
     * 24 MiB READ against exactly those bytes. A failure closes this handle.
     */
    fun checkPagedReads(beforeRead: (completedMiB: Int) -> Unit = {}) {
        requireReadyForIo()
        check(readOnlyPages && comparisonLimitBytes == 25165824)
        val page = ReadbackPage.SIZE
        val step = page / 4
        try {
            val pages = Array(3) { ByteArray(page) }
            for (i in 0 until 12) {
                beforeRead(i * 2)
                check(readForVerification(i.toLong() * step / blockSize,
                    pages[i / 4], i % 4 * step, step) == step)
            }
            fun checkResult(first: Int, relative: Int) {
                if (relative >= 0) {
                    val bad = first.toLong() + relative
                    throw ReadbackMismatchException(bad, bad / blockSize)
                }
            }
            for (i in pages.indices) {
                beforeRead(24 + i * 8)
                checkResult(i * page, compareVerifiedBatch(i.toLong() * page / blockSize, pages[i], 0, page))
            }
            beforeRead(48)
            var next = 1
            checkResult(0, compareVerifiedPages(0, 3 * page, pages[0]) { pages[next++] })
            check(next == 3)
        } catch (failure: Throwable) {
            runCatching { close() }
            throw failure
        }
    }

    private fun requireWritable() {
        check(!readOnlyPages) { "Read-only comparison handle" }
    }

    /** True only after explicit opt-in on an exclusive connection. */
    val supportsDirectVerifiedWrites: Boolean get() = !closed && !isFaulted && verifiedOutput != null

    /**
     * Use exactly one checked in-flight DATA OUT request and at most two queued
     * 2 MiB IN requests. Only for an already qualified combination of host,
     * adapter and disposable media. Never used for CBW, CSW or ordinary writes.
     */
    fun enableDirectVerifiedWrites() {
        requireReadyForIo()
        require(pipe is BulkWriteRequestProvider && pipe is BulkWriteLimit &&
            pipe.maxWriteRequestBytes >= 4194304)
        require(sizeBytes >= 25165824 && config.maxReadBlocksPerCommand >= 25165824 / blockSize)
        require(blockSize == 512 || blockSize == 4096)
        check(streamWindow == null) { "Direct transfers require a fresh dedicated handle" }
        try {
            enableWideOutput(4194304, 2097152)
            checkNotNull(queue).enableResponsiveRead()
            enableLongFinalComparison(25165824)
            val port = checkNotNull(pipe.openWriteRequest()) { "USB OUT requests unavailable" }
            try {
                verifiedOutput = VerifiedOutput(port, 4194304)
            } catch (error: Throwable) {
                runCatching { port.close() }
                throw error
            }
        } catch (failure: Throwable) {
            runCatching { close() }
            throw failure
        }
    }

    private fun openLarge(requestBytes: Int, batchBytes: Int, readBytes: Int, outputBytes: Int) {
        require(readBytes == requestBytes ||
            (readBytes == 2097152 && requestBytes == 1048576 && batchBytes == 8388608))
        require(pipe is BulkReadLimit && pipe.maxReadRequestBytes >= readBytes)
        require(pipe.outMaxPacketSize > 0 && 16384 % pipe.outMaxPacketSize == 0)
        requireReadyForIo()
        require(batchBytes == 4194304 || batchBytes == 8388608)
        require(blockSize >= 512 && batchBytes % blockSize == 0)
        require(sizeBytes >= 8388608L && 8388608 % blockSize == 0)
        require(config.maxReadBlocksPerCommand >= 8388608 / blockSize)
        check(streamWindow == null) { "Open a new dedicated handle before selecting a larger WRITE" }
        configureStream(requestBytes, true)
        try {
            check(openQueuedReadback(adaptive = true, readBytes = readBytes)) { "Large verified WRITEs require queued reads" }
            enableExtendedReadback()
            checkNotNull(queue).enableLongWindow()
            longOutput = LongTransferWindow(outputBytes, output = true)
            verifiedWriteLimitBytes = batchBytes
        } catch (failure: Throwable) {
            // Never leave a partly configured large-command stream available.
            runCatching { close() }
            throw failure
        }
    }

    /** Extend the independent comparison only. No WRITE or immediate read limit changes. */
    fun enableLongFinalComparison(bytes: Int) {
        requireReadyForIo()
        check(verifiedWriteLimitBytes == 8388608 && queue != null && longOutput != null)
        require(bytes in listOf(12582912,25165824) && bytes % blockSize == 0)
        require(bytes <= sizeBytes && bytes / blockSize in 1..65535)
        require(config.maxReadBlocksPerCommand >= bytes / blockSize)
        comparisonLimitBytes = bytes
    }

    private var loadingPage = false

    /**
     * Compare a longer independent READ with 8 MiB source pages. The first array
     * may be refilled only when nextPage is called. Supply one complete array
     * each time, zero padding the last sector when needed. No device operations
     * are allowed inside the callback. A callback failure retires the handle.
     */
    fun compareVerifiedPages(lba: Long, length: Int, first: ByteArray, nextPage: () -> ByteArray): Int {
        requireReadyForIo()
        require(first.size == ReadbackPage.SIZE)
        return compareVerifiedSlices(lba, length, ReadbackPage(first, 0)) {
            val data = nextPage()
            require(data.size == ReadbackPage.SIZE)
            ReadbackPage(data, 0)
        }
    }

    /** A direct image page may have a nonzero array offset. No page may straddle a request. */
    fun compareVerifiedSlices(lba: Long, length: Int, first: ReadbackPage, nextPage: () -> ReadbackPage): Int {
        requireReadyForIo()
        require(length in (ReadbackPage.SIZE + 1)..comparisonLimitBytes)
        require(length % blockSize == 0 && ReadbackPage.SIZE % blockSize == 0)
        check(comparisonLimitBytes == 25165824 && (readOnlyPages || verifiedWriteLimitBytes == ReadbackPage.SIZE))
        validateLbaRange(lba, length / blockSize)
        val queue = checkNotNull(queue)
        val comparator = readbackComparator ?: ReadbackComparator().also { readbackComparator = it }
        val start = System.nanoTime()
        val bad = transport.compareQueued(readCommand(lba, length / blockSize), queue,
            comparator, first.bytes, first.offset, length) {
            loadingPage = true
            try {
                nextPage().also { check(!closed) { "Device closed during comparison" } }
            } finally {
                loadingPage = false
            }
        }
        if (bad < 0 && length % 2097152 == 0) {
            queue.verified((System.nanoTime() - start) / (length / 2097152))
        }
        return bad
    }

    private var longOutput: LongTransferWindow? = null

    private fun configureStream(bytes: Int, grouped: Boolean) {
        requireReadyForIo()
        require(bytes == 262144 || bytes == 1048576)
        require(pipe is BulkWriteLimit && pipe.maxWriteRequestBytes >= bytes)
        require(pipe is BulkReadLimit && pipe.maxReadRequestBytes >= bytes)
        require(config.maxReadBlocksPerCommand.toLong() * blockSize >= (if (grouped) 2097152 else bytes))
        require(config.maxInChunkBytes == 16384 && config.maxOutChunkBytes == 4096 &&
            config.maxWriteBlocksPerCommand == 8) { "Cannot replace custom transfer limits" }
        check(readbackWindow == null) { "Qualified streaming uses a fixed readback request size" }
        check(streamLimit == 0 || (streamLimit == bytes && grouped == groupedStream)) { "Reopen to change the qualified limit" }
        if (streamWindow == null) {
            streamWindow = AdaptiveWriteWindow(blockSize, bytes, batched = true, qualified = true, grouped = grouped)
            batchScratch = null
            groupedStream = grouped
            streamLimit = bytes
        }
    }

    /** Last accepted queued IN size. Synchronous streams keep their original ceiling. */
    val streamInBytes: Int get() = queue?.selectedBytes ?: streamLimit.takeIf { it > 0 } ?: readbackChunkBytes

    val streamOutBytes: Int get() = longOutput?.selectedBytes ?: streamWindow?.requestBytes ?: adaptiveBatchOutBytes

    /**
     * Destructive image writer. Requires 256 KiB grouped writes or the explicitly
     * enabled qualified transfer size. Qualification also caps each read command.
     * Consume exactly [blocks] blocks without closing [source]. Report cumulative
     * verified bytes only after each flush and comparison. Stop on any exception.
     * A source or callback failure leaves prior verified batches on the target.
     */
    fun writeVerifiedFrom(
        source: InputStream,
        lba: Long,
        blocks: Long,
        onVerified: (Long) -> Unit = {},
    ): Long = streamImage(source, lba, blocks, false, onVerified)

    /**
     * Like writeVerifiedFrom, with one 2 MiB batch of source read-ahead.
     * Use a finite, independent source whose reads return in bounded time.
     * On failure the stream may have advanced one extra batch. The source remains
     * caller-owned and this call waits for any outstanding read before returning.
     * All disk access and progress callbacks stay on the calling thread.
     */
    fun writeVerifiedPrefetched(
        source: InputStream,
        lba: Long,
        blocks: Long,
        onVerified: (Long) -> Unit = {},
    ): Long = streamImage(source, lba, blocks, true, onVerified)

    private var protectHighWrites = false
    private var openingWatch: HighLbaCheck.Opening? = null
    private var highCheck: HighLbaCheck? = null
    private var plannedImageBytes = 0L
    internal var localTail: SourceTail? = null
        private set

    /** Additional logical bytes read from the local image in this address-check session. */
    var inspectedSourceBytes: Long = 0L
        internal set

    /** An extra sector compared successfully before its write batch. No claim of capacity. */
    var confirmedSourceLba: Long? = null
        internal set

    /**
     * Opt in with a caller-owned, regular whole file before reading its first byte.
     * Positional reads can only inform one additional destination observation.
     * Keep the scope inside the file lifetime and close the returned binding in a
     * finally block. Concurrent sequential access to the same descriptor must
     * synchronize on this channel, even for reads via a raw FileInputStream.
     * A positional read may temporarily move the native cursor on some JVMs.
     * This binding never closes the file.
     * An unsupported plan returns null. A failed observation prevents the write.
     */
    fun observeLocalImage(file: FileChannel, length: Long, checkActive: () -> Unit): Closeable? {
        requireReadyForIo()
        requireWritable()
        check(localTail == null) { "An image is already bound" }
        val plan = openingWatch ?: return null
        if (plan.tail < 0 || length != plannedImageBytes || highCheck != null) return null
        if (!file.isOpen || file.size() != length || file.position() != 0L) return null
        checkActive()
        val hint = SourceTail.fromStart(file, length, checkActive)
        localTail = hint
        return Closeable {
            if (localTail === hint) localTail = null
        }
    }

    /**
     * Also check for writes mirrored to the low 32 bits of a high address.
     * Use only on an exclusively owned medium. Applies to verified writes.
     * A preflight read may cover the entire projected range when it matches
     * the source. If [plannedBytes] covers whole sectors beyond 2^32,
     * observe the corresponding high sectors on a verified write from
     * LBA zero. Stop looking as soon as one differing sector is found.
     * Unknown and shorter lengths retain the high-write checks alone.
     * An inconclusive comparison can close the handle before a high WRITE,
     * even on a genuine device. A change detected afterwards latches the
     * handle. This cannot undo a write or guarantee physical placement.
     */
    @JvmOverloads
    fun enableHighLbaChecks(plannedBytes: Long = 0L) {
        requireReadyForIo()
        val boundary = HighLbaCheck.BOUNDARY
        protectHighWrites = blockCount > boundary
        val covered = minOf(blockCount, plannedBytes.coerceAtLeast(0L) / blockSize)
        highCheck = null
        localTail = null
        plannedImageBytes = 0L
        inspectedSourceBytes = 0L
        confirmedSourceLba = null
        openingWatch = if (covered > boundary) {
            HighLbaCheck.Opening(0L, boundary, minOf(covered - boundary, Int.MAX_VALUE.toLong()).toInt())
        } else null
    }

    /**
     * For sector-padded RAW images on exclusively owned media. Keep all
     * [enableHighLbaChecks] safeguards. For images of at least 24 MiB, also
     * observe a sector inside the planned write range on the first verified
     * batch. Reads at the original and the displaced address can alias when
     * storage wraps at a power of two that divides the displacement.
     *
     * Below the high-address boundary also watch up to 128 KiB at the end
     * after the first batch and again halfway through contiguous writes.
     * This may detect a wrap after data has already changed on disk.
     * Matching original contents or an unrelated address mapping can conceal
     * one. This cannot certify the capacity or replace either full check.
     * [startLba] identifies the absolute sector where this image will begin.
     */
    @JvmOverloads
    fun enableImageAddressChecks(plannedBytes: Long, startLba: Long = 0L) {
        requireReadyForIo()
        require(startLba in 0 until blockCount)
        enableHighLbaChecks(if (startLba == 0L) plannedBytes else 0L)
        if (plannedBytes < 25165824L || blockSize != 512 && blockSize != 4096) return
        val covered = 1L + (plannedBytes - 1L) / blockSize
        if (covered > blockCount - startLba) return
        // At most 2^32 sectors. This retains the dedicated high-address
        // observation, including a final partially filled sector.
        val distance = minOf(java.lang.Long.highestOneBit(covered - 1L), HighLbaCheck.BOUNDARY)
        val count = minOf(covered - distance, Int.MAX_VALUE.toLong()).toInt()
        val end = startLba + covered
        val tail = if (end <= HighLbaCheck.BOUNDARY) end - 1 else -1L
        openingWatch = HighLbaCheck.Opening(startLba, startLba + distance, count, tail)
        plannedImageBytes = plannedBytes
    }

    private var batchScratch: ByteArray? = null
    private var readbackComparator: ReadbackComparator? = null

    /** Write, sync and compare one caller-owned, block-aligned batch. Does not move the cursor. */
    fun writeVerifiedBatch(lba: Long, buffer: ByteArray, offset: Int, length: Int) {
        requireReadyForIo()
        validateSlice(buffer, offset, length, "Verified batch")
        require(length in 1..verifiedWriteLimitBytes)
        if (length > 2097152) {
            check(groupedStream && queue != null && comparisonLimitBytes >= length)
        }
        validateLbaRange(lba, length / blockSize)
        val policy = streamWindow ?: adaptivePolicy(true)
        verifiedTransfer(lba, buffer, offset, length, false, policy,
            if (queue == null) batchBuffer() else null, streamLimit)
    }

    /**
     * Writes the first [length] bytes of a direct page, synchronizes the device,
     * then compares each byte against the very same source. Keep the page stable
     * until this method returns. The page's position and limit are preserved.
     */
    fun writeVerifiedDirectBatch(lba: Long, page: ByteBuffer, length: Int) {
        requireReadyForIo()
        check(supportsDirectVerifiedWrites)
        require(page.isDirect && page.hasArray() && !page.isReadOnly && page.position() == 0)
        require(length in 1..verifiedWriteLimitBytes && length <= page.limit())
        verifiedTransfer(lba, page.array(), page.arrayOffset(), length, false,
            checkNotNull(streamWindow), null, streamLimit, page)
    }

    private fun batchBuffer(): ByteArray = batchScratch ?: (if (groupedStream) ByteArray(2097152)
        else verificationBuffer(if (streamLimit > 0) streamLimit else 1048576)).also { batchScratch = it }

    private fun streamImage(
        source: InputStream, lba: Long, blocks: Long, prefetch: Boolean, onVerified: (Long) -> Unit,
    ): Long {
        requireReadyForIo()
        requireWritable()
        require(lba in 0..blockCount && blocks in 0..(blockCount - lba)) { "Invalid range" }
        if (blocks == 0L) return 0
        val policy = streamWindow ?: adaptivePolicy(true)
        val total = blocks * blockSize
        val scratch = when {
            queue != null -> null
            groupedStream -> ByteArray(minOf(total, 2097152L).toInt())
            else -> verificationBuffer(minOf(total, if (streamLimit > 0) streamLimit.toLong() else 1048576L).toInt())
        }
        consumeImage(source, total, prefetch) { buffer, bytes, offset ->
            verifiedTransfer(lba + offset / blockSize, buffer, 0, bytes, false, policy, scratch, streamLimit)
            onVerified(offset + bytes)
        }
        return total
    }

    private fun verificationBuffer(length: Int): ByteArray {
        val count = minOf(config.maxReadBlocksPerCommand, 1048576 / blockSize)
        return ByteArray(minOf(length, count * blockSize))
    }

    private fun verifiedTransfer(
        lba: Long, buffer: ByteArray, offset: Int, length: Int,
        batchWrites: Boolean, policy: AdaptiveWriteWindow?,
        reusableScratch: ByteArray? = null,
        qualifiedIn: Int = 0,
        sourcePage: ByteBuffer? = null,
    ) {
        requireReadyForIo()
        requireWritable()
        validateSlice(buffer, offset, length, "Verified writes")
        if (length == 0) return
        val blocks = length / blockSize
        validateLbaRange(lba, blocks)
        val window = if (batchWrites) 65536 / blockSize else config.maxWriteBlocksPerCommand
        val queued = qualifiedIn > 0 && queue != null
        val scratch = if (queued) null else reusableScratch ?: verificationBuffer(length)
        val comparator = readbackComparator ?: ReadbackComparator().also { readbackComparator = it }
        val trial = if (queued && policy === streamWindow) {
            require(length <= verifiedWriteLimitBytes)
            longOutput?.begin(length)
        } else null
        // Allocate scratch (if needed) and validate the source before the CBW.
        val opening = openingWatch?.takeIf {
            it.start == lba && it.watch - lba >= blocks && lba + blocks <= HighLbaCheck.BOUNDARY
        }
        val follow = try {
            highCheck?.midpoint(lba, blocks)
        } catch (failure: Throwable) {
            runCatching { close() }
            throw failure
        }
        val guard = if (opening != null || follow != null || (protectHighWrites && lba + blocks > HighLbaCheck.BOUNDARY)) {
            highCheck ?: HighLbaCheck(this).also { highCheck = it }
        } else null
        // Read the observation sectors before the uncertain-write region.
        val before = try {
            val snapshots = if (opening != null) checkNotNull(guard).capturePrefix(opening, buffer, offset, blocks)
                else if (follow != null) listOf(follow) else guard?.capture(lba, buffer, offset, blocks)
            localTail?.beforeWrite()
            snapshots
        } catch (failure: Throwable) {
            runCatching { close() }
            throw failure
        } finally {
            // No source descriptor can outlive the first observation.
            localTail = null
        }
        val output = if (trial != null) verifiedOutput?.prepare(buffer, offset, length, sourcePage) else null
        try {
            writeChunked(lba, buffer, offset, blocks, advanceCursor = false, maxBlocks = window,
                policy = policy, longTrial = trial, output = output)
            // The ordinary flush tolerates unsupported commands. Verification must fail closed.
            synchronizeAll()
            if (scratch == null) {
                // A checked WRITE and sync can inform the first verification
                // READ. A failed status or comparison still latches this handle.
                if (trial?.suggestsSmallRead() == true) checkNotNull(queue).suggestSmallRead()
                val bad = compareVerifiedBatch(lba, buffer, offset, length)
                if (bad >= 0) {
                    val absolute = lba * blockSize + bad
                    throw ReadbackMismatchException(absolute, absolute / blockSize)
                }
                if (before != null) checkNotNull(guard).verify(before)
                if (trial != null) trial.verified() else policy?.batchVerified()
                return
            }
            var done = 0
            while (done < length) {
                val tuner = readbackWindow
                val bytes = minOf(length - done, scratch.size, tuner?.sampleBytes ?: Int.MAX_VALUE)
                val current = lba + done / blockSize
                val measuringWindow = tuner?.takeIf { it.measuring }
                val start = if (measuringWindow != null) System.nanoTime() else 0L
                if (tuner == null && qualifiedIn == 0) {
                    readBlocks(current, scratch, 0, bytes)
                } else {
                    transport.commandWithLimit(
                        readCommand(current, bytes / blockSize), scratch, bytes, true,
                        0, config.maxOutChunkBytes, tuner?.requestBytes ?: qualifiedIn,
                    )
                }
                val elapsed = if (measuringWindow != null) System.nanoTime() - start else 0L
                val mismatch = comparator.mismatch(buffer, offset + done, scratch, 0, bytes)
                if (mismatch >= 0) {
                    val absolute = lba * blockSize + done + mismatch
                    throw ReadbackMismatchException(absolute, absolute / blockSize)
                }
                measuringWindow?.verified(bytes, elapsed)
                done += bytes
            }
            if (before != null) checkNotNull(guard).verify(before)
            policy?.batchVerified()
        } catch (failure: Throwable) {
            // A failing transfer has already recorded the precise command.
            if (uncertainWriteCause != null) throw failure
            latchWriteFailure(lba, blocks, failure)
        }
    }

    private fun latchWriteFailure(lba: Long, blocks: Int, failure: Throwable): Nothing {
        // Latch first, before allocating or formatting diagnostics. Preserve
        // fatal VM and adapter errors instead of turning them into IOExceptions.
        uncertainWriteCause = failure
        if (failure !is Exception) throw failure
        val uncertain = WriteUncertainException(lba * blockSize, lba, blocks, failure)
        uncertainWriteCause = uncertain
        throw uncertain
    }

    private fun writeChunked(
        startLba: Long,
        buffer: ByteArray,
        offset: Int,
        totalBlocks: Int,
        advanceCursor: Boolean,
        maxBlocks: Int = config.maxWriteBlocksPerCommand,
        policy: AdaptiveWriteWindow? = null,
        longTrial: LongTransferWindow.Trial? = null,
        output: VerifiedOutput.Command? = null,
    ) {
        // Phone USB hosts often fail large single WRITE + CSW cycles.
        // Chunk only; never re-issue the same LBA WRITE after an ambiguous failure.
        var currentLba = startLba
        var remainingBlocks = totalBlocks
        var sourceOffset = offset
        while (remainingBlocks > 0) {
            val tuning = policy?.takeIf { longTrial == null }
            val probe = tuning?.initialProbe(remainingBlocks * blockSize, pipe.outMaxPacketSize)
            val limit = when {
                longTrial != null -> remainingBlocks
                policy == null -> maxBlocks
                else -> (probe?.commandBytes ?: policy.commandBytes) / blockSize
            }
            val chunkBlocks = minOf(limit, remainingBlocks)
            val chunkBytes = chunkBlocks * blockSize
            try {
                val start = if (policy != null) System.nanoTime() else 0L
                transport.commandWithLimit(
                    commandBlock = writeCommand(currentLba, chunkBlocks),
                    data = buffer,
                    dataLength = chunkBytes,
                    dataIn = false,
                    dataOffset = sourceOffset,
                    outLimit = policy?.requestBytes ?: config.maxOutChunkBytes,
                    probe = longTrial ?: probe,
                    output = output,
                )
                if (probe != null) tuning.acknowledged(probe, System.nanoTime() - start)
                else tuning?.completed(chunkBytes, System.nanoTime() - start, transport.fastestOutNs)
            } catch (failure: Throwable) {
                // DATA OUT may have completed while CSW was lost.
                latchWriteFailure(currentLba, chunkBlocks, failure)
            }
            currentLba += chunkBlocks.toLong()
            if (advanceCursor) {
                positionBytes += chunkBytes.toLong()
            }
            sourceOffset += chunkBytes
            remainingBlocks -= chunkBlocks
        }
    }

    private fun synchronizeAll() {
        val try16 = use16ByteCommands && !preferSync10
        if (try16) {
            try {
                transport.command(Scsi.synchronizeCache16(), null, 0, dataIn = false)
                return
            } catch (error: ScsiCommandException) {
                val sense = error.sense ?: throw error
                // Only a current, explicit invalid-opcode response permits changing CDB.
                if (error.status != BulkOnlyConstants.CSW_STATUS_FAILED || error.residue != 0L ||
                    (sense.responseCode != 0x70 && sense.responseCode != 0x72) ||
                    sense.senseKey != 5 || sense.additionalSenseCode != 0x20 ||
                    sense.additionalSenseQualifier != 0) throw error
            }
        }
        // LBA and block count zero request a full-device flush even on large media.
        transport.command(Scsi.synchronizeCache10(), null, 0, dataIn = false)
        if (try16) preferSync10 = true
    }

    override fun flush() {
        requireReadyForIo()
        requireWritable()
        try {
            synchronizeAll()
        } catch (error: ScsiCommandException) {
            if (error.isUnsupportedSynchronizeCache()) return
            throw IOException(error.usbFlushFailureMessage(positionBytes), error)
        }
    }

    /**
     * Requires a successful full-device SYNCHRONIZE CACHE before the first
     * verified write. A verified write synchronizes only after overwriting
     * data, so a drive that rejects the command would fail too late. Call this
     * once on a fresh handle before writing any data.
     *
     * On devices that use 16-byte commands, an explicit invalid-opcode reply to
     * SYNCHRONIZE CACHE (16) falls back to SYNCHRONIZE CACHE (10).
     *
     * @throws CacheSyncUnsupportedException if the drive rejects the command.
     * @throws IOException if the transport itself fails.
     */
    fun requireCacheSyncSupported() {
        requireReadyForIo()
        requireWritable()
        try {
            synchronizeAll()
        } catch (error: ScsiCommandException) {
            throw CacheSyncUnsupportedException(
                "The drive rejected SCSI SYNCHRONIZE CACHE, so verified writes cannot be confirmed",
                error,
            )
        }
    }

    override fun execute(
        commandBlock: ByteArray,
        data: ByteArray?,
        dataLength: Int,
        dataIn: Boolean,
        dataOffset: Int,
    ): ScsiTransferResult {
        requireReadyForIo()
        requireWritable()
        return transport.rawCommand(commandBlock, data, dataLength, dataIn, dataOffset)
    }

    override fun close() {
        if (closed) return
        closed = true
        localTail = null
        runCatching { verifiedOutput?.close() }
        verifiedOutput = null
        runCatching { queue?.close() }
        queue = null
        batchScratch = null
        highCheck = null
        readbackComparator = null
        if (claimed) runCatching { pipe.releaseInterface() }
        runCatching { pipe.close() }
    }

    private fun requireReadyForIo() {
        check(!loadingPage) { "A reference read cannot start a nested USB operation" }
        if (closed) throw IOException("ScsiBlockDevice is closed")
        if (!initialized) throw IllegalStateException("ScsiBlockDevice is not initialized; call init() first")
        val priorWrite = uncertainWriteCause
        if (priorWrite != null) {
            throw TransportFaultedException(
                "Device is latched after an uncertain write; close, reopen, and verify media before continuing.",
                priorWrite,
            )
        }
        if (transport.isFaulted) {
            throw TransportFaultedException(
                "USB BOT transport is faulted. Close and reopen the device.",
            )
        }
    }

    private fun validateSlice(buffer: ByteArray, offset: Int, length: Int, operation: String) {
        require(offset >= 0 && length >= 0 && offset <= buffer.size && length <= buffer.size - offset) {
            "Invalid buffer slice: offset=$offset length=$length size=${buffer.size}"
        }
        require(length % blockSize == 0) {
            "$operation must be block-aligned. length=$length blockSize=$blockSize"
        }
    }

    private fun validateLbaRange(lba: Long, blocks: Int) {
        require(lba >= 0L) { "LBA must be non-negative: $lba" }
        if (lba >= blockCount || blocks.toLong() > blockCount - lba) {
            throw IOException(
                "LBA range [$lba, ${lba + blocks.toLong()}) exceeds device capacity (blockCount=$blockCount)",
            )
        }
    }

    private fun waitUntilReady() {
        var lastError: Throwable? = null
        repeat(config.readyMaxAttempts) { attempt ->
            try {
                transport.command(Scsi.testUnitReady(), null, 0, dataIn = false)
                return
            } catch (error: ScsiCommandException) {
                if (error.isMissingMedium() || transport.isFaulted) throw error
                lastError = error
            } catch (error: IOException) {
                if (transport.isFaulted) throw error
                lastError = error
                transport.resetRecovery()
            }
            if (attempt + 1 < config.readyMaxAttempts) config.sleeper.sleep(config.readyRetryDelayMs)
        }
        throw IOException("USB device is not ready", lastError)
    }

    private fun readCapacity16() {
        val capacity = ByteArray(32)
        transport.command(Scsi.readCapacity16(capacity.size), capacity, capacity.size, dataIn = true)
        val parsed = ByteBuffer.wrap(capacity).order(ByteOrder.BIG_ENDIAN)
        val lastBlockAddress16 = parsed.long
        val blockSize16 = parsed.int
        val computedSize = BulkOnlyValidation.checkedCapacityBytes(lastBlockAddress16, blockSize16)
        lastBlockAddress = lastBlockAddress16
        blockSize = blockSize16
        blockCount = BulkOnlyValidation.checkedBlockCount(lastBlockAddress16)
        use16ByteCommands = true
        sizeBytes = computedSize
    }

    private fun currentLba(): Long {
        val lba = positionBytes / blockSize.toLong()
        if (lba > lastBlockAddress) throw IOException("LBA exceeds device capacity")
        return lba
    }

    private fun needs16ByteCommand(lba: Long, blocks: Int): Boolean {
        if (use16ByteCommands || lba > 0xffff_ffffL || blocks > 0xffff) return true
        val lastTouchedLba = lba + (blocks - 1).toLong()
        return lastTouchedLba > 0xffff_ffffL
    }

    private fun readCommand(lba: Long, blocks: Int): ByteArray =
        if (needs16ByteCommand(lba, blocks)) {
            Scsi.read16(lba, blocks)
        } else {
            Scsi.read10(lba.toInt(), blocks)
        }

    private fun writeCommand(lba: Long, blocks: Int): ByteArray =
        if (needs16ByteCommand(lba, blocks)) {
            Scsi.write16(lba, blocks)
        } else {
            Scsi.write10(lba.toInt(), blocks)
        }
}
