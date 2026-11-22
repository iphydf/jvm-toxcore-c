package chat.tox.share

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** A transfer and a sequence number in it. */
data class SeqId(
    val transfer: TransferId,
    val seq: Int,
)

/**
 * Congestion control for FT1 data as ngcft1 runs it: CUBIC on top of a flow
 * window (cubic.cpp over flow_only.cpp). Sizes are in bytes, times in seconds.
 *
 * Takes the most data each packet may carry.
 */
class Congestion(
    now: Double,
    private val maxData: Int,
) {
    private class Flying(
        val id: SeqId,
        var since: Double,
        val bytes: Int,
        /** Counts towards [inFlightBytes] (timed-out packets stop counting). */
        var accounted: Boolean,
        /** Already counted as reordered or lost. */
        var ignored: Boolean,
    )

    private var rttAverage: Double? = null
    private val flying = ArrayList<Flying>()

    var inFlightBytes: Int = 0
        private set
    private val reorders = Staged()
    private var lastUpdate: Double = now
    private var windowMax: Double = 2.0 * (maxData + OVERHEAD)

    // A warm start.
    private var sinceReduction: Double = 12.0

    private val segment: Int get() = maxData + OVERHEAD

    /** 2 s until we've measured one. */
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
            // CUBIC's 0.4 is in packets. ngcft1 uses it on bytes, which grows
            // the window about a thousand times slower.
            val scale = 0.4 * segment
            val k = (windowMax * (1 - 0.8) / scale).pow(1.0 / 3)
            return max(2.0 * segment, scale * (sinceReduction - k).pow(3) + windowMax)
        }

    val window: Double get() = min(cubicWindow, flowWindow)

    /** Shrinks the window, at most once every 4 round trips. */
    fun congestion() {
        if (sinceReduction < 4 * rtt) return
        val reduced = max(2.0 * segment, if (cubicWindow < windowMax) window * 0.8 else window)
        sinceReduction = 0.0
        windowMax = reduced
    }

    /** How many bytes of data to send now, the last call having been [dt] ago. */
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
     * Packets sent more than 6 round trips ago. They stop counting as in
     * flight.
     */
    fun timeouts(now: Double): List<SeqId> {
        val late = flying.filter { now - 6 * rtt > it.since }
        inFlightBytes -= late.sumOf { if (it.accounted) it.bytes else 0 }
        late.forEach { it.accounted = false }
        return late.map { it.id }
    }

    /** A packet went out, with this much data. */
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
     * The first is the packet the ack is for, the rest repeat earlier acks. An
     * ack for a packet that isn't the oldest in flight means one was skipped.
     * Otherwise it measures the round trip.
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
     * Forgets a packet that won't be sent again, or restarts the clock on one
     * that will, counting the loss once. False if it wasn't in flight.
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
     * Reordered acks over stages of 8 round trips: a stage much worse than the
     * long average means congestion (staged_ema.hpp).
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

        /** Whether the stage that ended shows congestion. */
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
            // Fewer acks than this say too little.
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
        /** 100 MiB/s, far above what links carry, so the CUBIC window is what limits. */
        const val MAX_RATE = 100.0 * 1024 * 1024

        /** What a packet costs on the wire besides its data: FT1, Tox, UDP and IPv4. */
        const val OVERHEAD = 4 + 46 + 8 + 20

        /**
         * Whole packets, and a whole segment more for any remainder. ngcft1
         * means to round up only sometimes, but compares an unsigned random
         * number with a negative one, so it always does.
         */
        fun packets(
            size: Long,
            extra: Long,
            n: Long,
        ): Long = Math.floorDiv(n, size) * size + (if (Math.floorMod(n, size) == 0L) 0 else extra)
    }
}
