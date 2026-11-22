package chat.tox.share

import chat.tox.sync.Bytes

/** How fast and how much of each file goes each way, as transfer_stats_systems.cpp tallies it. */
data class Stats(
    /** Bytes a second, over the last second. */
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

    /** Both ways of one file. */
    private class Way {
        val up = Direction()
        val down = Direction()
    }

    private val files = HashMap<Bytes, Way>()

    /** Bytes of the file we sent, resent ones too. */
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
