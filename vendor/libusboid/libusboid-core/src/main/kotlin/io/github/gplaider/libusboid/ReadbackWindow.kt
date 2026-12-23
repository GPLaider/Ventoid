package io.github.gplaider.libusboid

/** Compare equal amounts of real, verified data before switching to full commands. */
internal class ReadbackWindow(limit: Int, maxCommand: Int, packet: Int) {
    private val sizes = intArrayOf(16384, 65536, 131072).filter {
        it <= limit && it <= maxCommand && it % packet.coerceAtLeast(1) == 0
    }
    private val sample = minOf(maxCommand, 131072)
    private var candidate = 0
    private var best = 0
    private var fastest = Long.MAX_VALUE
    private var probing = sizes.size > 1 && sizes.first() == 16384
    val requestBytes: Int get() = sizes[if (probing) candidate else best]
    val sampleBytes: Int get() = if (probing) sample else Int.MAX_VALUE
    val measuring: Boolean get() = probing

    init {
        require(sizes.firstOrNull() == 16384) { "Readback tuning requires 16 KiB IN support" }
    }

    fun verified(bytes: Int, ns: Long) {
        if (!probing || bytes != sample || ns <= 0L) return
        if (ns < fastest * 0.9) {
            fastest = ns
            best = candidate
        }
        candidate++
        probing = candidate == 1 || (candidate < sizes.size && ns < 2.0 * fastest)
    }
}
