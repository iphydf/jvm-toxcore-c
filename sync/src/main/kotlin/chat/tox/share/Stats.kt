package chat.tox.share

import chat.tox.sync.Bytes

/** Transfer rates and totals of one file, up and down. */
data class Stats(
    /** Rate in bytes/s over the last second. */
    val rateUp: Double,
    val rateDown: Double,
    val totalUp: ULong,
    val totalDown: ULong,
)

class Tally {
    private class Direction {
        /** Bytes in the last second, newest first. */
        var recent: List<Pair<Double, Int>> = emptyList()
        var total: ULong = 0u

        fun add(
            now: Double,
            n: Int,
        ) {
            recent = listOf(now to n) + lastSecond(now, recent)
            total += n.toULong()
        }

        fun rate(now: Double): Double = lastSecond(now, recent).sumOf { it.second }.toDouble()
    }

    private class Way {
        val up = Direction()
        val down = Direction()
    }

    private val files = HashMap<Bytes, Way>()

    /** Count bytes sent for the file. This includes resent bytes. */
    fun sent(
        now: Double,
        fid: Bytes,
        n: Int,
    ) = files.getOrPut(fid) { Way() }.up.add(now, n)

    fun received(
        now: Double,
        fid: Bytes,
        n: Int,
    ) = files.getOrPut(fid) { Way() }.down.add(now, n)

    fun stats(
        now: Double,
        fid: Bytes,
    ): Stats = files[fid]?.let { Stats(it.up.rate(now), it.down.rate(now), it.up.total, it.down.total) } ?: Stats(0.0, 0.0, 0u, 0u)

    private companion object {
        fun lastSecond(
            now: Double,
            recent: List<Pair<Double, Int>>,
        ): List<Pair<Double, Int>> = recent.takeWhile { it.first > now - 1 }
    }
}
