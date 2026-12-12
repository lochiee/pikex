// SPDX-License-Identifier: AGPL-3.0-only
// Adapted from Piko's LoadingSpeedSampler. Samples bytes received from the CDN during loading.
package pikex.playback

import kotlin.time.TimeSource

class LoadingSpeed(private val clock: TimeSource = TimeSource.Monotonic) {
    private var start = clock.markNow()
    private var lastSample = start
    private var startBytes: Long? = null
    private var lastBytes = 0L
    private var average: Double? = null

    fun sample(receivedBytes: Long?): String? {
        if (receivedBytes == null) {
            startBytes = null
            average = null
            return null
        }
        val baseline = startBytes
        if (baseline == null || receivedBytes < lastBytes) {
            start = clock.markNow()
            lastSample = start
            startBytes = receivedBytes
            lastBytes = receivedBytes
            average = null
            return null
        }
        val elapsed = lastSample.elapsedNow().inWholeMilliseconds
        if (elapsed < 350) return average?.let { formatTransferRate(it.toLong()) }
        val delta = receivedBytes - lastBytes
        lastSample = clock.markNow()
        lastBytes = receivedBytes
        val sinceStart = start.elapsedNow().inWholeMilliseconds
        val previous = average
        if (previous == null && sinceStart < 1500 &&
            (sinceStart < 600 || receivedBytes - baseline < 256 * 1024 || delta == 0L)
        ) return null
        val rate = delta * 1000.0 / elapsed
        average = if (previous == null || previous == 0.0) rate else previous * .45 + rate * .55
        return formatTransferRate(checkNotNull(average).toLong())
    }
}

fun formatTransferRate(bytesPerSecond: Long): String {
    val kb = bytesPerSecond.coerceAtLeast(0) / 1024.0
    if (kb < 1000) return "${kb.toLong()} KB/s"
    val tenths = (kb / 1024 * 10).toLong()
    return "${tenths / 10}.${tenths % 10} MB/s"
}
