package chat.tox.share

import chat.tox.sync.Bytes
import chat.tox.sync.sha1
import java.util.TreeMap
import java.util.TreeSet
import kotlin.random.Random

/** SHA1 hash of file info. */
typealias FileId = Bytes

enum class Priority(
    /** Ticks a file waits between picking chunks. */
    val waits: Int,
) {
    HIGHEST(0),
    HIGH(1),
    NORMAL(2),
    LOW(4),
    LOWEST(8),
}

/**
 * Share and download files in a group SHA1 swarm. We fetch file info first.
 * Then we request chunks from available peers and check every chunk SHA1. The
 * caller forwards [Transfers] outputs here and sends our outputs.
 *
 * We pick random chunk offsets with [random]. Downloaders will request
 * different chunks and exchange data.
 */
class Swarm<P : Comparable<P>>(
    private val random: Random,
) {
    private sealed class Holding {
        data object Everything : Holding()

        data class Some(
            val chunks: Set<Int>,
        ) : Holding()
    }

    private class File<P> {
        var info: Info? = null
        var infoAsked: Double? = null
        val have = TreeSet<Int>()
        val asked = TreeMap<Int, Pair<P, Double>>()

        /**
         * This maps participating peers to available chunks (possibly none yet).
         */
        val holders = TreeMap<P, Holding>()

        /**
         * This stores the next announcement time and backoff interval while downloading.
         */
        var announce: Pair<Double, Double>? = null

        /** True if we want the chunks, not just the info. */
        var wanted = false
        var priority = Priority.NORMAL

        /** Ticks since the file last picked chunks. */
        var waited = 0

        /** The offset that the client reads the file from. We favour the chunks from there on. */
        var readHead: ULong = 0u

        /**
         * Chunk index by SHA1 for downloaded or shared files. We skip indexing
         * learned files, because file info can be huge.
         */
        var index: Map<Bytes, List<Int>> = emptyMap()

        /** Index the chunks if we download or share the file. */
        fun indexed() {
            val inf = info ?: return
            if (index.isNotEmpty() || !(wanted || have.isNotEmpty())) return
            val built = HashMap<Bytes, List<Int>>()
            inf.chunks.forEachIndexed { n, h -> built[h] = listOf(n) + built[h].orEmpty() }
            index = built
        }
    }

    /** This buffers received bytes for an accepted transfer. */
    private sealed class Incoming {
        abstract val fid: FileId
        val parts = mutableListOf<Bytes>()

        class InfoOf(
            override val fid: FileId,
        ) : Incoming()

        class ChunkOf(
            override val fid: FileId,
            val chunks: List<Int>,
        ) : Incoming()
    }

    sealed class Output<P> {
        data class Send<P>(
            val peer: P,
            val packet: Packet,
        ) : Output<P>()

        data class SendAll<P>(
            val packet: Packet,
        ) : Output<P>()

        /** This output delivers file info before any chunks arrive. */
        data class Learned<P>(
            val fid: FileId,
            val info: Info,
        ) : Output<P>()

        /** A chunk that matches its SHA1. Write it at offset [chunk] times the chunk size. */
        data class Chunk<P>(
            val fid: FileId,
            val chunk: Int,
            val bytes: Bytes,
        ) : Output<P>()

        data class Finished<P>(
            val fid: FileId,
        ) : Output<P>()
    }

    private val files = TreeMap<FileId, File<P>>()
    private val incoming = HashMap<Pair<P, TransferId>, Incoming>()

    /** The file that picks chunks first in the next tick. */
    private var turn: FileId? = null

    fun download(
        p: P,
        fid: FileId,
    ) {
        learn(p, fid)
        want(fid)
    }

    /** Fetch only file info from a peer to display metadata. */
    fun learn(
        p: P,
        fid: FileId,
    ) {
        files.getOrPut(fid) { File() }.holders[p] = Holding.Everything
    }

    /**
     * Download file chunks from this info. We request chunks from known holders
     * and peers replying to announcements.
     */
    fun fetch(inf: Info) {
        val fid = inf.hash
        val f = files.getOrPut(fid) { File() }
        if (f.info == null) f.info = inf
        want(fid)
    }

    private fun want(fid: FileId) {
        val f = files[fid] ?: return
        f.wanted = true
        if (f.announce == null) f.announce = 0.0 to FIRST_GAP
        f.indexed()
    }

    /** Stop requesting file chunks until [fetch]. */
    fun pause(fid: FileId) {
        files[fid]?.let {
            it.wanted = false
            it.announce = null
        }
    }

    fun prioritise(
        priority: Priority,
        fid: FileId,
    ) {
        files[fid]?.priority = priority
    }

    /**
     * The client reads the file from [offset] on. We ask for the chunks from
     * there first half of the time.
     */
    fun readFrom(
        offset: ULong,
        fid: FileId,
    ) {
        files[fid]?.readHead = offset
    }

    /** Share a file that we have all chunks of. */
    fun share(
        fid: FileId,
        inf: Info,
    ) {
        val f = files.getOrPut(fid) { File() }
        f.info = inf
        f.have.clear()
        f.have.addAll(0 until inf.chunkCount)
        f.announce = null
        f.index = emptyMap()
        val whole =
            File<P>().apply {
                info = inf
                have.addAll(f.have)
                indexed()
            }
        f.index = whole.index
    }

    /**
     * Get the file and chunk that a REQUEST from a peer asks for, or null if we
     * can't send it. The chunk is null if the peer asks for the info. We send
     * either with [Transfers].
     */
    fun wants(packet: Packet): Pair<FileId, Int?>? {
        if (packet !is Packet.Request) return null
        return when (packet.kind) {
            FileKind.SHA1_INFO -> {
                if (files[packet.id]?.info != null) packet.id to null else null
            }

            FileKind.SHA1_CHUNK -> {
                files.entries.firstNotNullOfOrNull { (file, f) ->
                    f.index[packet.id]
                        .orEmpty()
                        .firstOrNull { it in f.have }
                        ?.let { file to it }
                }
            }

            else -> {
                null
            }
        }
    }

    fun fileInfo(fid: FileId): Info? = files[fid]?.info

    /**
     * Handle the packets of a peer about our files: HAVE, BITSET, HAVE_ALL,
     * chunk REQUESTs and PC1 announcements. We answer announcements with the
     * chunks we have. Peers that announce a file or ask for its chunks take part
     * in the file. They then hear of the chunks we get.
     */
    fun heard(
        p: P,
        packet: Packet,
    ): List<Output<P>> {
        when {
            packet is Packet.Have && packet.kind == FileKind.SHA1_INFO -> {
                holding(p, packet.chunks.map { it.toInt() }, packet.id)
            }

            packet is Packet.Bitset && packet.kind == FileKind.SHA1_INFO -> {
                // The first chunk is the top bit.
                val set = (0 until 8 * packet.bits.size).filter { i -> (packet.bits[i / 8].toInt() shr (7 - i % 8)) and 1 == 1 }
                holding(p, set.map { packet.first.toInt() + it }, packet.id)
            }

            packet is Packet.HaveAll && packet.kind == FileKind.SHA1_INFO -> {
                files[packet.id]?.holders?.set(p, Holding.Everything)
            }

            packet is Packet.Request && packet.kind == FileKind.SHA1_CHUNK -> {
                takingPart(p, packet.id)
            }

            packet is Packet.Announce -> {
                val fid = packet.id.slice(minOf(4, packet.id.size), packet.id.size)
                val f = files[fid]
                if (announcing(fid) == packet.id && f != null) {
                    holding(p, emptyList(), fid)
                    val inf = f.info
                    if (inf != null && f.have.isNotEmpty()) return haves(fid, inf, f.have).map { Output.Send(p, it) }
                }
            }
        }
        return emptyList()
    }

    /**
     * Record the chunks of the file that the peer has (possibly none). We drop
     * indices past the end. Without the info, we don't know the end, so we drop
     * them all.
     */
    private fun holding(
        p: P,
        ns: List<Int>,
        fid: FileId,
    ) {
        val f = files[fid] ?: return
        val n = f.info?.chunkCount ?: 0
        val old = f.holders[p]
        if (old == Holding.Everything) return
        val theirs = ((old as? Holding.Some)?.chunks.orEmpty() + ns.filter { it < n }).toSet()
        f.holders[p] = if (n > 0 && theirs.size == n) Holding.Everything else Holding.Some(theirs)
    }

    /** If a peer asks for or offers chunk [h], it takes part in the file of [h]. */
    private fun takingPart(
        p: P,
        h: Bytes,
    ) {
        for ((fid, f) in files.entries.toList()) if (h in f.index) holding(p, emptyList(), fid)
    }

    /**
     * Return true if we should take a transfer that [Transfers] offered. We take
     * an info that we're missing, and a chunk that we're missing and isn't
     * already coming.
     */
    fun offered(
        p: P,
        i: TransferId,
        kind: FileKind,
        fid: Bytes,
        size: ULong,
    ): Boolean {
        if (kind == FileKind.SHA1_CHUNK) takingPart(p, fid)
        val f = files[fid]
        if (kind == FileKind.SHA1_INFO && f != null && f.info == null && size <= MAX_INFO &&
            incoming.values.none { it is Incoming.InfoOf && it.fid == fid }
        ) {
            incoming[p to i] = Incoming.InfoOf(fid)
            return true
        }
        if (kind == FileKind.SHA1_CHUNK) {
            val coming =
                incoming.values
                    .filterIsInstance<Incoming.ChunkOf>()
                    .flatMap { c -> c.chunks.map { c.fid to it } }
                    .toSet()
            val missing =
                files.entries.firstNotNullOfOrNull { (file, g) ->
                    if (!g.wanted) return@firstNotNullOfOrNull null
                    val ns = g.index[fid].orEmpty().filter { it !in g.have && (file to it) !in coming }
                    if (ns.isEmpty()) null else Triple(file, g, ns)
                }
            if (missing != null) {
                val (file, g, ns) = missing
                if (size == (g.info?.chunkLength(ns[0]) ?: 0).toULong()) {
                    incoming[p to i] = Incoming.ChunkOf(file, ns)
                    ns.forEach { g.asked.remove(it) }
                    return true
                }
            }
        }
        return false
    }

    /** Receive ordered bytes for an accepted transfer. */
    fun got(
        p: P,
        i: TransferId,
        bytes: Bytes,
    ) {
        incoming[p to i]?.parts?.add(bytes)
    }

    /** An accepted transfer ended. We keep the data only if its SHA1 matches. */
    fun received(
        p: P,
        i: TransferId,
        ok: Boolean,
    ): List<Output<P>> {
        val came = incoming.remove(p to i) ?: return emptyList()
        if (!ok) return emptyList()
        val bytes = Bytes.concat(came.parts)
        when (came) {
            is Incoming.InfoOf -> {
                if (sha1(bytes) != came.fid) return emptyList()
                val inf = Info.decode(bytes) ?: return emptyList()
                files[came.fid]?.let {
                    it.info = inf
                    it.indexed()
                }
                return listOf(Output.Learned(came.fid, inf))
            }

            is Incoming.ChunkOf -> {
                val f = files[came.fid] ?: return emptyList()
                val inf = f.info ?: return emptyList()
                if (came.chunks.isEmpty() || sha1(bytes) != inf.chunkHash(came.chunks[0])) return emptyList()
                f.have.addAll(came.chunks)
                val done = f.have.size == inf.chunkCount
                if (done) f.announce = null
                val tell =
                    f.holders.keys.filter { it != p }.map {
                        Output.Send(
                            it,
                            Packet.Have(
                                FileKind.SHA1_INFO,
                                came.fid,
                                came.chunks.map { n ->
                                    n.toUInt()
                                },
                            ),
                        )
                    }
                return came.chunks.map { Output.Chunk<P>(came.fid, it, bytes) } + tell +
                    listOfNotNull(if (done) Output.Finished(came.fid) else null)
            }
        }
    }

    /** Get the file of the chunk that an accepted transfer brings. */
    fun receiving(
        p: P,
        i: TransferId,
    ): FileId? = (incoming[p to i] as? Incoming.ChunkOf)?.fid

    /**
     * Request missing file info and chunks. We fetch file info from a peer
     * before downloading available chunks. A peer receives at most
     * [MAX_REQUESTS] chunk requests and at most a third of the file in random
     * runs. We rotate the starting file across ticks. A lower [Priority] file
     * waits extra ticks between picks.
     */
    fun tick(now: Double): List<Output<P>> {
        for (f in files.values) f.asked.values.removeAll { it.second <= now - CHUNK_RETRY }
        val start = turn
        val order = if (start == null) files.keys.toList() else files.tailMap(start).keys.toList() + files.headMap(start).keys.toList()
        val counts = HashMap<P, Int>()
        for (f in files.values) for ((p, _) in f.asked.values) counts.merge(p, 1, Int::plus)
        for ((key, c) in incoming) if (c is Incoming.ChunkOf) counts.merge(key.first, 1, Int::plus)
        var asking =
            incoming.values.count { it is Incoming.InfoOf } +
                files.values.count { f -> f.info == null && f.infoAsked.let { it != null && it > now - INFO_RETRY } }
        val asks = mutableListOf<Output<P>>()
        for (fid in order) {
            val f = files[fid] ?: continue
            val inf = f.info
            if (inf == null) {
                if (asking < MAX_INFO_REQUESTS && f.infoAsked.let { it == null || it <= now - INFO_RETRY } && f.holders.isNotEmpty()) {
                    val p = f.holders.keys.elementAt(random.nextInt(f.holders.size))
                    f.infoAsked = now
                    asks.add(Output.Send(p, Packet.Request(FileKind.SHA1_INFO, fid)))
                    asking++
                }
                continue
            }
            if (!f.wanted) continue
            if (f.waited < f.priority.waits) {
                f.waited++
                continue
            }
            val coming =
                incoming.values
                    .filterIsInstance<Incoming.ChunkOf>()
                    .filter { it.fid == fid }
                    .flatMap { it.chunks }
                    .toSet()

            fun needed(n: Int) = n !in f.have && n !in f.asked && n !in coming
            val picked = mutableListOf<Pair<P, Int>>()
            for ((p, held) in f.holders) {
                val count = inf.chunkCount
                val room = minOf(MAX_REQUESTS - (counts[p] ?: 0), maxOf(1, count / 3))
                val from = random.nextInt(count)
                val headAt = (f.readHead / inf.chunkSize.toULong()).let { if (it < count.toULong()) it.toInt() else 0 }
                val taken = picked.map { it.second }.toSet()

                fun wanting(n: Int) = (held == Holding.Everything || n in (held as Holding.Some).chunks) && needed(n) && n !in taken
                val ns = mixed(room, ((from until count) + (0 until from)).filter(::wanting), (headAt until count).filter(::wanting))
                picked.addAll(ns.map { p to it })
                counts.merge(p, ns.size, Int::plus)
            }
            for ((p, n) in picked.asReversed()) f.asked[n] = p to now
            f.waited = 0
            for ((p, n) in picked) inf.chunkHash(n)?.let { asks.add(Output.Send(p, Packet.Request(FileKind.SHA1_CHUNK, it))) }
        }
        turn = order.getOrNull(1)
        val announces = mutableListOf<Output<P>>()
        for (fid in order) {
            val f = files[fid] ?: continue
            val (at, gap) = f.announce ?: continue
            if (at > now) continue
            f.announce = now + gap to 2 * gap
            announces.add(Output.SendAll(Packet.Announce(announcing(fid))))
        }
        return announces + asks
    }

    /**
     * Take up to [n] items from two lists. For each item, a coin toss picks the
     * list to take the next one from. Once a list runs out, we take from the
     * other.
     */
    private fun mixed(
        n: Int,
        xs: List<Int>,
        ys: List<Int>,
    ): List<Int> {
        val out = mutableListOf<Int>()
        var a = xs
        var b = ys
        while (out.size < n) {
            val heads = random.nextBoolean()
            val x = (if (heads) a else b).firstOrNull() ?: a.firstOrNull() ?: b.firstOrNull() ?: break
            out.add(x)
            a = a.filter { it != x }
            b = b.filter { it != x }
        }
        return out
    }

    /**
     * A peer joined the group and may have our downloads. Announce them
     * sooner.
     */
    fun joined(now: Double) {
        for (f in files.values) f.announce = f.announce?.let { (at, gap) -> now + 0.1 * maxOf(0.0, at - now) to 0.9 * gap }
    }

    fun leave(p: P) {
        for (f in files.values) {
            f.holders.remove(p)
            f.asked.values.removeAll { it.first == p }
        }
        incoming.keys.removeAll { it.first == p }
    }

    companion object {
        /** We ask for the info of a file again after this long without it. */
        private const val INFO_RETRY = 15.0

        /** We ask for a chunk again if it hasn't come after this long. */
        private const val CHUNK_RETRY = 60.0

        /** The most chunk requests and transfers open with each peer. */
        private const val MAX_REQUESTS = 5

        /** Maximum concurrent info requests. */
        private const val MAX_INFO_REQUESTS = 6

        /**
         * We announce a file that we download straight away, then after this
         * long. The gap doubles each time after that.
         */
        private const val FIRST_GAP = 60.0

        /** Maximum chunk count per BITSET. */
        private const val BITSET_CHUNKS = 8 * 512

        /** We refuse larger infos. */
        val MAX_INFO: ULong = 100uL * 1024u * 1024u

        /** Encode the PC1 announcement of a file. This is the kind, then the ID. */
        fun announcing(fid: FileId): Bytes = Bytes.of(FileKind.SHA1_INFO.kind.toInt(), 0, 0, 0) + fid

        /** Build HAVE_ALL or BITSET packets for local chunks. */
        private fun haves(
            fid: FileId,
            inf: Info,
            ours: Set<Int>,
        ): List<Packet> {
            val count = inf.chunkCount
            if (ours.size == count) return listOf(Packet.HaveAll(FileKind.SHA1_INFO, fid))
            return (0 until count step BITSET_CHUNKS).map { first ->
                val n = (minOf(BITSET_CHUNKS, count - first) + 7) / 8
                val bits =
                    ByteArray(n) { byte ->
                        (0..7)
                            .fold(0) { b, j ->
                                if (first + 8 * byte + j in
                                    ours
                                ) {
                                    b or (1 shl (7 - j))
                                } else {
                                    b
                                }
                            }.toByte()
                    }
                Packet.Bitset(FileKind.SHA1_INFO, fid, first.toUInt(), Bytes.of(bits))
            }
        }
    }
}
