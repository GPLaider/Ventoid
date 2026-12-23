package io.github.gplaider.libusboid

/**
 * Compare equal amounts of data. A reduction in bytes per request can
 * reduce wait time proportionally, without improving total throughput.
 * Keep the current ceiling after such a losing trial. Leave room for the
 * overhead of a single unqueued probe, but keep exploring a latency
 * plateau (at least twice the cost per byte) or a clear nonlinear gain.
 * This filter only gates further trials. It cannot accept a transfer.
 */
internal fun followsByteRate(projectedNs: Double, referenceNs: Long): Boolean =
    referenceNs > 0 && projectedNs >= referenceNs * 0.75 && projectedNs < referenceNs * 1.75
