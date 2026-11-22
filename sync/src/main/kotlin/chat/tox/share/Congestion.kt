package chat.tox.share

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Transfer ID and packet sequence number. */
data class SeqId(
    val transfer: TransferId,
    val seq: Int,
)

/**
 * Congestion control for FT1 data. We run CUBIC on top of a flow window, like
 * NGCFT1. Sizes are in bytes and times in seconds.
 *
 * [maxData] is the most data that each packet may carry.
 */
class Congestion(
    now: Double,
    private val maxData: Int,
) {
    private class Flying(
        val id: SeqId,
        var since: Double,
        val bytes: Int,
        /** True while it counts towards [inFlightBytes]. Timed-out packets stop counting. */
        var accounted: Boolean,
        /** True once counted as reordered or lost. */
        var ignored: Boolean,
    )

    private var rttAverage: Double? = null
    private val flying = ArrayList<Flying>()

    var inFlightBytes: Int = 0
        private set
    private val reorders = Staged()
    private var lastUpdate: Double = now
    private var windowMax: Double = 2.0 * (maxData + OVERHEAD)

    // Start as if the last reduction was 12 seconds ago (a warm start).
    private var sinceReduction: Double = 12.0

    private val segment: Int get() = maxData + OVERHEAD

    /** The round-trip time, 2 s until we've measured one. */
    val rtt: Double get() = rttAverage?.let { max(0.005, min(2.0, it)) } ?: 2.0

    private fun addRtt(sample: Double) {
        rttAverage =
            rttAverage?.let { old ->
                val alpha = if (sample > 3 * old) 0.00002 else 0.0002
                alpha * sample + (1 - alpha) * old
            } ?: sample
    }

    private val flowWindow: Double get() = max(MAX_RATE * rtt, 2.0 * maxData)

    private val cubicWindow: Double
        get() {
            // CUBIC's 0.4 is in packets, and we scale it to bytes. NGCFT1 uses
            // 0.4 on bytes, which grows the window about a thousand times more
            // slowly.
            val scale = 0.4 * segment
            val k = (windowMax * (1 - 0.8) / scale).pow(1.0 / 3)
            return max(2.0 * segment, scale * (sinceReduction - k).pow(3) + windowMax)
        }

    val window: Double get() = min(cubicWindow, flowWindow)

    /** Shrink the window, at most once every 4 round trips. */
    fun congestion() {
        if (sinceReduction < 4 * rtt) return
        val reduced = max(2.0 * segment, if (cubicWindow < windowMax) window * 0.8 else window)
        sinceReduction = 0.0
        windowMax = reduced
    }

    /** Get how many bytes of data to send now. The last call was [dt] ago. */
    fun canSend(
        now: Double,
        dt: Double,
    ): Int {
        if (reorders.stage(dt, 8 * rtt)) congestion()
        val space = floor(flowWindow).toLong() - inFlightBytes
        val flowLimited = floor(minOf(space.toDouble(), 1.5 * flowWindow / dt + 0.5, 1.2 * MAX_RATE * dt + 0.5)).toLong()
        val flow = if (space < maxData) 0L else packets(maxData.toLong(), segment.toLong(), flowLimited)
        if (flying.isNotEmpty() || now - lastUpdate <= 4 * rtt) sinceReduction += dt
        val cubic = floor(cubicWindow).toLong() - inFlightBytes
        val perTick = max(floor(cubicWindow / rtt * dt + 0.5).toLong(), segment.toLong())
        val whole = packets(segment.toLong(), segment.toLong(), min(cubic, perTick))
        return if (flow == 0L || cubic < segment) 0 else min(whole, flow).toInt()
    }

    /**
     * Get the packets sent more than 6 round trips ago. They stop counting as
     * in flight.
     */
    fun timeouts(now: Double): List<SeqId> {
        val late = flying.filter { now - 6 * rtt > it.since }
        inFlightBytes -= late.sumOf { if (it.accounted) it.bytes else 0 }
        late.forEach { it.accounted = false }
        return late.map { it.id }
    }

    /** Record a packet that we sent with [size] bytes of data. */
    fun sent(
        now: Double,
        i: SeqId,
        size: Int,
    ) {
        flying.add(Flying(i, now, size + OVERHEAD, accounted = true, ignored = false))
        inFlightBytes += size + OVERHEAD
        lastUpdate = now
    }

    /**
     * Handle an ack. The first ID is the packet that the ack is for, and the
     * rest repeat earlier acks. If that packet isn't the oldest in flight, the
     * oldest one was skipped. Otherwise, we measure the round trip.
     */
    fun acked(
        now: Double,
        ids: List<SeqId>,
    ) {
        val primary = ids.firstOrNull() ?: return
        lastUpdate = now
        val i = flying.indexOfFirst { it.id == primary }
        val first = flying.indexOfFirst { !it.ignored }
        when {
            i >= 0 && first >= 0 && !flying[i].ignored && i != first -> {
                flying[i].ignored = true
                flying[first].ignored = true
                reorders.add(1.0)
            }

            i >= 0 && first >= 0 && !flying[i].ignored -> {
                reorders.add(0.0)
                addRtt(now - flying[i].since)
            }

            else -> {
                reorders.add(0.0)
            }
        }
        for (id in ids) {
            val n = flying.indexOfFirst { it.id == id }
            if (n >= 0) remove(n)
        }
    }

    private fun remove(n: Int) {
        val f = flying.removeAt(n)
        if (f.accounted) inFlightBytes -= f.bytes
    }

    /**
     * Handle a lost packet. If we won't send it again ([discard]), we forget
     * it. Otherwise, we restart its clock for the resend. We count each loss
     * once. Return false if the packet wasn't in flight.
     */
    fun lost(
        now: Double,
        discard: Boolean,
        i: SeqId,
    ): Boolean {
        val n = flying.indexOfFirst { it.id == i }
        if (n < 0) return false
        val f = flying[n]
        when {
            discard -> {
                remove(n)
            }

            f.ignored -> {
                f.since = now
            }

            else -> {
                f.since = now
                congestion()
                f.ignored = true
            }
        }
        return true
    }

    /**
     * Tracks reordered acks in stages of 8 round trips. A stage much worse than
     * the long-term average means congestion.
     */
    private class Staged {
        var average = 0.0
        var recent = 0.0
        var spread = 0.0
        var stageSum = 0.0
        var stageDev = 0.0
        var count = 0
        var elapsed = 0.0

        fun add(v: Double) {
            stageSum += v
            stageDev += abs(average - v)
            count++
        }

        /** Return true if the stage that ended shows congestion. */
        fun stage(
            dt: Double,
            duration: Double,
        ): Boolean {
            if (count <= 0) return false
            if (elapsed + dt < duration) {
                elapsed += dt
                return false
            }
            val newAverage = stageSum / count
            val newDev = stageDev / count
            val newRecent = 0.25 * newAverage + 0.75 * recent
            // We don't trust a stage with fewer acks than this.
            val confident = count >= 64
            val worse = confident && newRecent - spread > (average + 0.001) * 1.2
            recent = if (confident && !worse) newRecent else average
            average = 0.01 * newAverage + 0.99 * average
            spread = 0.01 * newDev + 0.99 * spread
            stageSum = 0.0
            stageDev = 0.0
            count = 0
            elapsed = 0.0
            return worse
        }
    }

    private companion object {
        /** 100 MiB/s. This is far faster than any link. The CUBIC window is the real limit. */
        const val MAX_RATE = 100.0 * 1024 * 1024

        /** The bytes that a packet costs on the wire besides its data: the FT1, Tox, UDP and IPv4 headers. */
        const val OVERHEAD = 4 + 46 + 8 + 20

        /**
         * Count whole packets, and a whole segment more for any remainder. The
         * NGCFT1 code means to round up only sometimes, but compares an unsigned
         * random number with a negative one, so it always rounds up.
         */
        fun packets(
            size: Long,
            extra: Long,
            n: Long,
        ): Long = Math.floorDiv(n, size) * size + (if (Math.floorMod(n, size) == 0L) 0 else extra)
    }
}
