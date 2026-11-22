package chat.tox.share

import chat.tox.sync.Bytes
import kotlin.random.Random

/**
 * Sharing files with a group's peers, compatible with Green-Sky's clients:
 * [Transfers] and [Swarm] wired together. The caller passes in the group's
 * custom packets and the time, and sends what comes out.
 *
 * Takes the most data our Tox's lossy group packets carry (its largest custom
 * lossy packet, less 4).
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

    /** The files of the chunks we send. */
    private val outgoing = HashMap<Pair<P, TransferId>, FileId>()
    private val tally = Tally()

    sealed class Output<P> {
        /** As a private custom packet, lossless unless [Packet.lossless] says otherwise. */
        data class Send<P>(
            val peer: P,
            val packet: Packet,
        ) : Output<P>()

        /** As a public lossless custom packet. */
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

        /** A checked chunk, to write at its index times the chunk size. */
        data class Chunk<P>(
            val fid: FileId,
            val chunk: Int,
            val bytes: Bytes,
        ) : Output<P>()

        /** The peer asks for a chunk we have. [sendChunk] sends it. */
        data class ChunkWanted<P>(
            val peer: P,
            val fid: FileId,
            val chunk: Int,
        ) : Output<P>()

        data class Finished<P>(
            val fid: FileId,
        ) : Output<P>()

        /**
         * The peer asks for the group's messages in the range. [answerHistory]
         * sends them. Totato leaves out those from before the peer first
         * joined.
         */
        data class HistoryWanted<P>(
            val peer: P,
            val range: History.Range,
        ) : Output<P>()

        /** The messages a peer sent for a range we asked for, newest first. */
        data class HistoryCame<P>(
            val peer: P,
            val entries: List<History.Entry>,
        ) : Output<P>()
    }

    /** A custom packet from a peer. Packets that aren't ours do nothing. */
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

    /** Sends the peer the chunk it asked for with [Output.ChunkWanted]. */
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

    /** Passes what the transfers report on to the swarm: offers, bytes and ends. */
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

    /** Call it often while transfers run (ngcft1 does every 5 ms). */
    fun tick(now: Double): List<Output<P>> {
        val outs = fromTransfer(now, transfers.tick(now))
        return outs + swarm.tick(now).map(::fromSwarm)
    }

    fun download(
        p: P,
        fid: FileId,
    ) = swarm.download(p, fid)

    /** Gets only the info of a file a peer shared, which [Output.Learned] reports. */
    fun learn(
        p: P,
        fid: FileId,
    ) = swarm.learn(p, fid)

    /** Downloads the chunks of a file by its info, which [Output.Learned] gave, maybe before a restart. */
    fun fetch(inf: Info) = swarm.fetch(inf)

    fun pause(fid: FileId) = swarm.pause(fid)

    fun prioritise(
        priority: Priority,
        fid: FileId,
    ) = swarm.prioritise(priority, fid)

    /** The client reads the file from this byte on, as when playing it. */
    fun readFrom(
        offset: ULong,
        fid: FileId,
    ) = swarm.readFrom(offset, fid)

    fun stats(
        now: Double,
        fid: FileId,
    ): Stats = tally.stats(now, fid)

    /** Whether transfers run, which want [tick] every few ms. Otherwise once a second is enough. */
    val busy: Boolean get() = transfers.active

    /** Shares a file with the group, as a message with this ID. Its chunks go out through [Output.ChunkWanted]. */
    fun share(
        messageId: UInt,
        inf: Info,
    ): List<Output<P>> {
        val fid = inf.hash
        swarm.share(fid, inf)
        return listOf(Output.SendAll(Packet.Message(messageId, FileKind.SHA1_INFO, fid)))
    }

    /** Serves a file we have whole without announcing it, as after a restart. */
    fun seed(inf: Info) = swarm.share(inf.hash, inf)

    /**
     * Asks the peer for the last two days of the group's messages, as totato
     * does when a peer joins. The time is seconds since the Unix epoch.
     */
    fun requestHistory(
        unixNow: ULong,
        p: P,
    ): List<Output<P>> {
        val r = History.lastTwoDays(unixNow)
        askedLogs.getOrPut(p) { mutableListOf() }.add(0, r)
        return listOf(Output.Send(p, Packet.Request(FileKind.HISTORY_RANGE, r.encode())))
    }

    /** Sends the peer the messages it asked for with [Output.HistoryWanted]. */
    fun answerHistory(
        now: Double,
        p: P,
        r: History.Range,
        entries: List<History.Entry>,
    ): List<Output<P>> = start(now, p, FileKind.HISTORY_RANGE, r.encode(), History.encodeLog(entries))

    /** A peer joined the group. */
    fun joined(now: Double) = swarm.joined(now)

    /** The peer left the group. */
    fun leave(p: P) {
        transfers.leave(p)
        swarm.leave(p)
        askedLogs.remove(p)
        logs.keys.removeAll { it.first == p }
        outgoing.keys.removeAll { it.first == p }
    }

    private companion object {
        /**
         * Chunks we send a peer at once. Clients ask a peer for 5 at a time, so
         * only stale requests go over this, and those are dropped.
         */
        const val MAX_SENDING = 8

        /** Larger chatlogs are refused, as totato does. */
        val MAX_LOG: ULong = 64uL * 1024u * 1024u
    }
}
