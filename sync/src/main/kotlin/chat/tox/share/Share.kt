package chat.tox.share

import chat.tox.sync.Bytes
import kotlin.random.Random

/**
 * File sharing with the peers of a group over the NGC extensions. This wires
 * [Transfers] and [Swarm] together. The caller passes in the custom packets of
 * the group and the time, and sends the outputs.
 *
 * [maxData] is the most data that our lossy group packets carry. This is the
 * largest custom lossy packet minus 4 bytes.
 */
class Share<P : Comparable<P>>(
    now: Double,
    maxData: Int,
    random: Random,
) {
    private val transfers = Transfers<P>(now, maxData, random)
    private val swarm = Swarm<P>(Random(random.nextLong()))
    private val askedLogs = HashMap<P, MutableList<History.Range>>()
    private val logs = HashMap<Pair<P, TransferId>, MutableList<Bytes>>()

    /** The file of each outgoing chunk transfer. */
    private val outgoing = HashMap<Pair<P, TransferId>, FileId>()
    private val tally = Tally()

    sealed class Output<P> {
        /** Send as a private custom packet, lossless unless [Packet.lossless] says otherwise. */
        data class Send<P>(
            val peer: P,
            val packet: Packet,
        ) : Output<P>()

        /** Send as a public lossless custom packet. */
        data class SendAll<P>(
            val packet: Packet,
        ) : Output<P>()

        /** The peer shared a file in the group, by message ID. [download] fetches it. */
        data class Shared<P>(
            val peer: P,
            val messageId: UInt,
            val fid: FileId,
        ) : Output<P>()

        data class Learned<P>(
            val fid: FileId,
            val info: Info,
        ) : Output<P>()

        /** A checked chunk. Write it at offset [chunk] times the chunk size. */
        data class Chunk<P>(
            val fid: FileId,
            val chunk: Int,
            val bytes: Bytes,
        ) : Output<P>()

        /** A peer requested an available chunk. Call [sendChunk] to reply. */
        data class ChunkWanted<P>(
            val peer: P,
            val fid: FileId,
            val chunk: Int,
        ) : Output<P>()

        data class Finished<P>(
            val fid: FileId,
        ) : Output<P>()

        /**
         * A peer requested group messages in this range. Call [answerHistory]
         * to reply. Other clients omit messages from before that peer joined.
         */
        data class HistoryWanted<P>(
            val peer: P,
            val range: History.Range,
        ) : Output<P>()

        /** This carries peer messages for a requested range (newest first). */
        data class HistoryCame<P>(
            val peer: P,
            val entries: List<History.Entry>,
        ) : Output<P>()
    }

    /** Handle a custom packet from a peer. Packets of other protocols are ignored. */
    fun receive(
        now: Double,
        p: P,
        channel: Channel,
        bytes: Bytes,
    ): List<Output<P>> {
        val packet = Packet.decode(channel, bytes) ?: return emptyList()
        val heard = swarm.heard(p, packet).map(::fromSwarm)
        val fromTransfers = fromTransfer(now, transfers.receive(now, p, packet))
        val shared =
            listOfNotNull(
                (packet as? Packet.Message)?.takeIf { it.kind == FileKind.SHA1_INFO }?.let { Output.Shared(p, it.messageId, it.id) },
                (packet as? Packet.Request)
                    ?.takeIf { it.kind == FileKind.HISTORY_RANGE }
                    ?.let { History.decodeRange(it.id) }
                    ?.let { Output.HistoryWanted(p, it) },
            )
        val outs = heard + fromTransfers
        val wanted = swarm.wants(packet) ?: return outs + shared
        val (fid, chunk) = wanted
        if (chunk == null) {
            val inf = swarm.fileInfo(fid) ?: return outs + shared
            return outs + start(now, p, FileKind.SHA1_INFO, fid, inf.encode()) + shared
        }
        return if (room(p)) outs + Output.ChunkWanted(p, fid, chunk) + shared else outs + shared
    }

    private fun room(p: P): Boolean = transfers.sending(p) < MAX_SENDING

    /** Send a peer the chunk requested via [Output.ChunkWanted]. */
    fun sendChunk(
        now: Double,
        p: P,
        fid: FileId,
        n: Int,
        bytes: Bytes,
    ): List<Output<P>> {
        val inf = swarm.fileInfo(fid) ?: return emptyList()
        if (!room(p) || bytes.size != inf.chunkLength(n)) return emptyList()
        val h = inf.chunkHash(n) ?: return emptyList()
        val (i, outs) = offer(now, p, FileKind.SHA1_CHUNK, h, bytes) ?: return emptyList()
        outgoing[p to i] = fid
        return fromTransfer(now, outs)
    }

    private fun offer(
        now: Double,
        p: P,
        kind: FileKind,
        name: Bytes,
        bytes: Bytes,
    ): Pair<TransferId, List<Transfers.Output<P>>>? =
        transfers.start(now, p, kind, name, bytes.size.toULong()) { off, len -> bytes.slice(off.toInt(), off.toInt() + len) }

    private fun start(
        now: Double,
        p: P,
        kind: FileKind,
        name: Bytes,
        bytes: Bytes,
    ): List<Output<P>> = offer(now, p, kind, name, bytes)?.let { fromTransfer(now, it.second) }.orEmpty()

    /** Pass offers, bytes and ends from the transfers on to the swarm. */
    private fun fromTransfer(
        now: Double,
        outs: List<Transfers.Output<P>>,
    ): List<Output<P>> =
        outs.flatMap { o ->
            when (o) {
                is Transfers.Output.Send -> {
                    val packet = o.packet
                    if (packet is Packet.Data) outgoing[o.peer to packet.transfer]?.let { tally.sent(now, it, packet.data.size) }
                    listOf(Output.Send(o.peer, packet))
                }

                is Transfers.Output.Offered -> {
                    val range = if (o.kind == FileKind.HISTORY_RANGE) History.decodeRange(o.id) else null
                    val asked = askedLogs[o.peer]
                    if (range != null && asked != null && range in asked && o.size <= MAX_LOG) {
                        asked.removeAll { it == range }
                        logs[o.peer to o.transfer] = mutableListOf()
                        fromTransfer(now, transfers.accept(now, o.peer, o.transfer))
                    } else if (swarm.offered(o.peer, o.transfer, o.kind, o.id, o.size)) {
                        fromTransfer(now, transfers.accept(now, o.peer, o.transfer))
                    } else {
                        transfers.decline(o.peer, o.transfer)
                        emptyList()
                    }
                }

                is Transfers.Output.Got -> {
                    val log = logs[o.peer to o.transfer]
                    if (log != null) {
                        log.add(o.bytes)
                    } else {
                        swarm.receiving(o.peer, o.transfer)?.let { tally.received(now, it, o.bytes.size) }
                        swarm.got(o.peer, o.transfer, o.bytes)
                    }
                    emptyList()
                }

                is Transfers.Output.Received -> {
                    val parts = logs.remove(o.peer to o.transfer)
                    if (parts != null) {
                        listOfNotNull(if (o.ok) History.decodeLog(Bytes.concat(parts))?.let { Output.HistoryCame(o.peer, it) } else null)
                    } else {
                        swarm.received(o.peer, o.transfer, o.ok).map(::fromSwarm)
                    }
                }

                is Transfers.Output.Sent -> {
                    outgoing.remove(o.peer to o.transfer)
                    emptyList()
                }
            }
        }

    private fun fromSwarm(o: Swarm.Output<P>): Output<P> =
        when (o) {
            is Swarm.Output.Send -> Output.Send(o.peer, o.packet)
            is Swarm.Output.SendAll -> Output.SendAll(o.packet)
            is Swarm.Output.Learned -> Output.Learned(o.fid, o.info)
            is Swarm.Output.Chunk -> Output.Chunk(o.fid, o.chunk, o.bytes)
            is Swarm.Output.Finished -> Output.Finished(o.fid)
        }

    /** Call this often while transfers run (NGCFT1 clients do every 5 ms). */
    fun tick(now: Double): List<Output<P>> {
        val outs = fromTransfer(now, transfers.tick(now))
        return outs + swarm.tick(now).map(::fromSwarm)
    }

    fun download(
        p: P,
        fid: FileId,
    ) = swarm.download(p, fid)

    /** Get only the info of a file that a peer shared. [Output.Learned] reports it. */
    fun learn(
        p: P,
        fid: FileId,
    ) = swarm.learn(p, fid)

    /**
     * Download the chunks of a file from its info. The info comes from
     * [Output.Learned], possibly before a restart.
     */
    fun fetch(inf: Info) = swarm.fetch(inf)

    fun pause(fid: FileId) = swarm.pause(fid)

    fun prioritise(
        priority: Priority,
        fid: FileId,
    ) = swarm.prioritise(priority, fid)

    /** Set the read head to [offset] to prioritise chunks during playback. */
    fun readFrom(
        offset: ULong,
        fid: FileId,
    ) = swarm.readFrom(offset, fid)

    fun stats(
        now: Double,
        fid: FileId,
    ): Stats = tally.stats(now, fid)

    /** True while transfers run. They want a [tick] every few ms. Otherwise, once a second is enough. */
    val busy: Boolean get() = transfers.active

    /** Share a file with the group using message [messageId]. Chunk requests emit [Output.ChunkWanted]. */
    fun share(
        messageId: UInt,
        inf: Info,
    ): List<Output<P>> {
        val fid = inf.hash
        swarm.share(fid, inf)
        return listOf(Output.SendAll(Packet.Message(messageId, FileKind.SHA1_INFO, fid)))
    }

    /**
     * Serve a complete file without announcing (for example after a restart).
     */
    fun seed(inf: Info) = swarm.share(inf.hash, inf)

    /**
     * Ask the peer for the last two days of the group's messages. Other clients
     * do this when a peer joins. [unixNow] is in seconds since the Unix epoch.
     */
    fun requestHistory(
        unixNow: ULong,
        p: P,
    ): List<Output<P>> {
        val r = History.lastTwoDays(unixNow)
        askedLogs.getOrPut(p) { mutableListOf() }.add(0, r)
        return listOf(Output.Send(p, Packet.Request(FileKind.HISTORY_RANGE, r.encode())))
    }

    /** Send a peer the messages requested via [Output.HistoryWanted]. */
    fun answerHistory(
        now: Double,
        p: P,
        r: History.Range,
        entries: List<History.Entry>,
    ): List<Output<P>> = start(now, p, FileKind.HISTORY_RANGE, r.encode(), History.encodeLog(entries))

    /** A peer joined the group. */
    fun joined(now: Double) = swarm.joined(now)

    fun leave(p: P) {
        transfers.leave(p)
        swarm.leave(p)
        askedLogs.remove(p)
        logs.keys.removeAll { it.first == p }
        outgoing.keys.removeAll { it.first == p }
    }

    private companion object {
        /**
         * The most chunks that we send a peer at once. Clients ask a peer for 5
         * at a time. Only stale requests go over this limit, and we drop those.
         */
        const val MAX_SENDING = 8

        /** Other clients refuse larger chatlogs too. */
        val MAX_LOG: ULong = 64uL * 1024u * 1024u
    }
}
