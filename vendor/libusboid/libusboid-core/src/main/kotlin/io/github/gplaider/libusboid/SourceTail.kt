package io.github.gplaider.libusboid

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** A local hint adds an actual USB observation. It can never declare success or reject a drive by itself. */
internal class SourceTail(
    private val length: Long,
    val beforeWrite: () -> Unit = {},
    private val readAt: (Long, ByteBuffer) -> Int,
) {
    init { require(length >= 24L * 1048576) }
    var probes = 0
        private set
    var inspected = 0L
        private set

    fun choose(start: Long, last: Long, lower: Long, b: Int, fill: Byte): Long? {
        require(b == 512 || b == 4096)
        require(fill.toInt() == 0 || fill.toInt() == -1)
        require(start >= 0 && start < lower && lower <= last && last < 4294967296L)
        require(last - start == (length - 1) / b)
        check(probes == 0)
        return search(start, last, lower, b, fill, null)
    }

    internal fun choosePattern(
        start: Long, last: Long, lower: Long, b: Int, pattern: ByteArray,
    ): Long? {
        require(b == 512 || b == 4096)
        require(pattern.size == 65536)
        require(start >= 0 && start < lower && lower <= last && last < 4294967296L)
        require(last - start == (length - 1) / b)
        check(probes == 0)
        return search(start, last, lower, b, 0, pattern)
    }

    private fun search(
        start: Long, last: Long, lower: Long, b: Int, fill: Byte, template: ByteArray?,
    ): Long? {
        val span = 65536
        val reference = if (template != null) template else ByteArray(span).also {
            if (fill.toInt() != 0) it.fill(fill)
        }
        val fallback = if (ReadbackComparator.nativeComparisonEnabled) null else ReadbackComparator()
        val page = ByteBuffer.allocate(span)
        var end = last + 1
        while (probes < 256 && end > lower) {
            val at = maxOf(lower, end - span / b)
            val offset = (at - start) * b
            val take = (minOf(length, (end - start) * b) - offset).toInt()
            check(take in 1..span)
            val templateOffset = if (template == null) 0 else span - ((end - at) * b).toInt()
            check(templateOffset >= 0 && take <= span - templateOffset)
            page.clear().limit(take)
            probes++
            if (readAt(offset,page) != take || page.position() != take || page.limit() != take) {
                throw IOException("Incomplete source observation at $offset")
            }
            inspected += take
            val data = page.array()
            val first = fallback?.mismatch(data, 0, reference, templateOffset, take)
                ?: NativeReadback.compare(data, 0, reference, templateOffset, take)
            if (first >= 0) {
                var index = take - 1
                if (fallback == null) {
                    while (index - first >= 4096 &&
                        data[index] == reference[templateOffset + index]) {
                        if (NativeReadback.compare(
                                data, index - 4095,
                                reference, templateOffset + index - 4095, 4096,
                            ) >= 0) break
                        index -= 4096
                    }
                }
                while (index > first && data[index] == reference[templateOffset + index]) index--
                return at + index / b
            }
            end = at
        }
        return null
    }

    companion object {
        fun fromStart(file: FileChannel, length: Long, checkActive: () -> Unit): SourceTail {
            return SourceTail(length, beforeWrite = {
                checkActive()
                synchronized(file) {
                    if (file.size() != length) throw IOException("Source length changed before writing")
                }
                checkActive()
            }) { at, page ->
                checkActive()
                val count = synchronized(file) {
                    checkActive()
                    val pos = file.position()
                    val n = file.read(page, at)
                    if (file.position() != pos || file.size() != length) {
                        throw IOException("Source cursor or length changed while sampling")
                    }
                    n
                }
                checkActive()
                count
            }
        }
    }
}
