package chat.tox.share

import chat.tox.sync.Bytes
import java.util.TreeMap
import kotlin.random.Random

/**
 * Manage FT1 group file transfers using peer identifier [P]. Supply incoming
 * packets, timestamps and decisions here and transmit outgoing packets.
 *
 * Unlike other NGCFT1 implementations, a receiving transfer buffers at most
 * [MAX_AHEAD] packets past a gap and aborts when the sender stalls. Peers
 * cannot force larger buffers.
 */
class Transfers<P : Comparable<P>>(
    now: Double,
    /**
     * The most data that our lossy group packets carry. This is the largest
     * custom lossy packet minus 4 bytes.
     */
    private val maxData: Int,
    private val random: Random,
) {
    private class Peer {
        val sends = TreeMap<TransferId, Sending>()
        val receives = TreeMap<TransferId, Receiving>()
        val offers = TreeMap<TransferId, Triple<FileKind, Bytes, ULong>>()
        var nextSend: TransferId = 0
        var nextTurn: TransferId = 0
        var control: Congestion? = null
        var packetData: Int = 0
    }

    private enum class SendState { INIT_SENT, SENDING_DATA, FINISHING }

    private class Sending(
        val kind: FileKind,
        val id: Bytes,
        var state: SendState,
        var inits: Int,
        var active: Double,
        val size: ULong,
        var sentBytes: ULong,
        val unacked: TreeMap<Int, Bytes>,
        var nextSeq: Int,
        val source: (ULong, Int) -> Bytes,
    )

    private class Receiving(
        val size: ULong,
        var gotBytes: ULong,
        var active: Double,
        var done: Boolean,
        val pending: TreeMap<Int, Bytes>,
        var expected: Int,
        var recentSeqs: List<Int>,
    )

    sealed class Output<P> {
        data class Send<P>(
            val peer: P,
            val packet: Packet,
        ) : Output<P>()

        /** A peer offered a file. Call [accept] to start receiving. */
        data class Offered<P>(
            val peer: P,
            val transfer: TransferId,
            val kind: FileKind,
            val id: Bytes,
            val size: ULong,
        ) : Output<P>()

        /** This delivers received file bytes at [offset]. */
        data class Got<P>(
            val peer: P,
            val transfer: TransferId,
            val offset: ULong,
            val bytes: Bytes,
        ) : Output<P>()

        /** A receiving transfer ended. [ok] is true if we got all of it. */
        data class Received<P>(
            val peer: P,
            val transfer: TransferId,
            val ok: Boolean,
        ) : Output<P>()

        /** A sending transfer ended. [ok] is true if the peer got all of it. */
        data class Sent<P>(
            val peer: P,
            val transfer: TransferId,
            val ok: Boolean,
        ) : Output<P>()
    }

    private val peers = TreeMap<P, Peer>()
    private var lastTick: Double = now

    private fun peerOf(p: P): Peer = peers.getOrPut(p) { Peer() }

    /**
     * Offer the peer a file. [bytes] must return exactly as many bytes as asked
     * for at an offset. Return null for an empty file, or if all 256 transfer
     * IDs are in use.
     */
    fun start(
        now: Double,
        p: P,
        kind: FileKind,
        fileId: Bytes,
        size: ULong,
        bytes: (ULong, Int) -> Bytes,
    ): Pair<TransferId, List<Output<P>>>? {
        if (size == 0uL) return null
        val peer = peers[p] ?: Peer()
        val i = ((peer.nextSend..255) + (0..255)).firstOrNull { it !in peer.sends } ?: return null
        peer.sends[i] = Sending(kind, fileId, SendState.INIT_SENT, 1, now, size, 0u, TreeMap(), 0, bytes)
        peer.nextSend = (peer.nextSend + 1) and 0xff
        peers[p] = peer
        return i to listOf(Output.Send(p, Packet.Init(kind, size, i, fileId)))
    }

    /** Take a file offered to us in [Output.Offered]. */
    fun accept(
        now: Double,
        p: P,
        i: TransferId,
    ): List<Output<P>> {
        val peer = peers[p] ?: return emptyList()
        val (_, _, size) = peer.offers.remove(i) ?: return emptyList()
        peer.receives[i] = Receiving(size, 0u, now, false, TreeMap(), 0, emptyList())
        return listOf(Output.Send(p, Packet.InitAck(i, maxData, 0)))
    }

    /** Forget a file offered to us in [Output.Offered]. */
    fun decline(
        p: P,
        i: TransferId,
    ) {
        peerOf(p).offers.remove(i)
    }

    /** Handle an incoming peer packet. We ignore unrelated non-transfer packets. */
    fun receive(
        now: Double,
        p: P,
        packet: Packet,
    ): List<Output<P>> =
        when (packet) {
            is Packet.Init -> offered(p, packet.kind, packet.size, packet.transfer, packet.id)
            is Packet.Init2 -> offered(p, packet.kind, packet.size, packet.transfer, packet.id)
            is Packet.InitAck -> initAcked(now, p, packet.transfer, packet.maxData)
            is Packet.Data -> got(now, p, packet.transfer, packet.seq, packet.data)
            is Packet.DataAck -> dataAcked(now, p, packet.transfer, packet.seqs)
            else -> emptyList()
        }

    private fun offered(
        p: P,
        kind: FileKind,
        size: ULong,
        i: TransferId,
        fileId: Bytes,
    ): List<Output<P>> {
        peerOf(p).offers[i] = Triple(kind, fileId, size)
        return listOf(Output.Offered(p, i, kind, fileId, size))
    }

    private fun initAcked(
        now: Double,
        p: P,
        i: TransferId,
        size: Int,
    ): List<Output<P>> {
        val peer = peers[p] ?: return emptyList()
        val s = peer.sends[i] ?: return emptyList()
        if (s.state != SendState.INIT_SENT || size < 16) return emptyList()
        // NGCFT1 picks a random limit from 1020 to 1220, and so do we.
        val limit = minOf(size, maxData, 1020 + random.nextInt(0, 201))
        if (peer.control == null) {
            peer.control = Congestion(now, limit)
            peer.packetData = limit
        }
        s.state = SendState.SENDING_DATA
        s.active = now
        return emptyList()
    }

    private fun got(
        now: Double,
        p: P,
        i: TransferId,
        seq: Int,
        bytes: Bytes,
    ): List<Output<P>> {
        val r = peers[p]?.receives?.get(i) ?: return emptyList()
        if (bytes.size == 0) return emptyList()
        r.active = now
        // Sequence numbers wrap. The lower half is ahead of the gap, and we've passed
        // on the upper half already.
        val ahead = (seq - r.expected) and 0xffff
        // Don't ack packets that we don't keep. The sender will send them again.
        if (ahead in MAX_AHEAD until SEQ_HALF) return emptyList()
        if (!r.done && ahead < MAX_AHEAD) r.pending[seq] = bytes
        r.recentSeqs = (listOf(seq) + r.recentSeqs).take(ACK_COUNT)
        val outs = deliver(p, i, r)
        val finished = !r.done && r.gotBytes >= r.size
        r.done = r.done || finished
        return outs + Output.Send(p, Packet.DataAck(i, r.recentSeqs)) + listOfNotNull(if (finished) Output.Received(p, i, true) else null)
    }

    /** Pass on the bytes that now follow without a gap, up to the end of the file. */
    private fun deliver(
        p: P,
        i: TransferId,
        r: Receiving,
    ): List<Output<P>> {
        val outs = mutableListOf<Output<P>>()
        while (true) {
            val bytes = r.pending.remove(r.expected) ?: break
            r.expected = (r.expected + 1) and 0xffff
            val left = r.size - r.gotBytes
            outs.add(Output.Got(p, i, r.gotBytes, if (left >= bytes.size.toULong()) bytes else bytes.slice(0, left.toInt())))
            r.gotBytes += bytes.size.toULong()
        }
        return outs
    }

    private fun dataAcked(
        now: Double,
        p: P,
        i: TransferId,
        seqs: List<Int>,
    ): List<Output<P>> {
        val peer = peers[p] ?: return emptyList()
        val s = peer.sends[i] ?: return emptyList()
        if (s.state == SendState.INIT_SENT) return emptyList()
        s.active = now
        seqs.forEach { s.unacked.remove(it) }
        peer.control?.acked(now, seqs.map { SeqId(i, it) })
        val complete = s.sentBytes >= s.size && s.unacked.isEmpty()
        if (complete) peer.sends.remove(i)
        return if (complete) listOf(Output.Sent(p, i, true)) else emptyList()
    }

    /**
     * Resend timed-out data, send new data as far as congestion control
     * allows, and give up on transfers that went quiet. Call this often while
     * transfers run (NGCFT1 clients do every 5 ms).
     */
    fun tick(now: Double): List<Output<P>> {
        val dt = now - lastTick
        lastTick = now
        return peers.entries.toList().flatMap { (p, peer) ->
            val recvOuts = tickReceives(now, p, peer)
            val control = peer.control
            recvOuts + if (control == null) retryInits(now, 2.0, p, peer) else tickSends(now, dt, p, peer, control)
        }
    }

    private fun tickReceives(
        now: Double,
        p: P,
        peer: Peer,
    ): List<Output<P>> {
        val running = peer.receives.size

        fun quiet(r: Receiving) = !r.done && now - r.active >= GIVE_UP_AFTER * running
        val outs = peer.receives.filter { quiet(it.value) }.map { Output.Received(p, it.key, false) }
        peer.receives.values.removeAll { r -> if (r.done) now - r.active >= LINGER_FOR else quiet(r) }
        return outs
    }

    /**
     * Send INIT again if the peer hasn't answered for a while, or give up.
     * Before the first INIT_ACK from the peer, we have no round trip time to go
     * by, so we assume the longest.
     */
    private fun retryInits(
        now: Double,
        roundTrip: Double,
        p: P,
        peer: Peer,
    ): List<Output<P>> {
        val outs = mutableListOf<Output<P>>()
        for ((i, s) in peer.sends.entries.toList()) {
            if (s.state != SendState.INIT_SENT || now - s.active < INIT_RETRY * minOf(roundTrip, 2.0)) continue
            if (s.inits >= MAX_INITS) {
                peer.sends.remove(i)
                outs.add(Output.Sent(p, i, false))
            } else {
                s.inits++
                s.active = now
                outs.add(Output.Send(p, Packet.Init(s.kind, s.size, i, s.id)))
            }
        }
        return outs
    }

    /**
     * Give up on quiet transfers, resend timed-out data while there's room,
     * then send new data with the rest, taking the transfers in turn.
     */
    private fun tickSends(
        now: Double,
        dt: Double,
        p: P,
        peer: Peer,
        c: Congestion,
    ): List<Output<P>> {
        val late = c.timeouts(now).toSet()
        var room = c.canSend(now, dt)
        val initOuts = retryInits(now, c.rtt, p, peer)
        val running = peer.sends.size
        val gone = peer.sends.filter { (_, s) -> s.state != SendState.INIT_SENT && now - s.active >= GIVE_UP_AFTER * running }
        gone.keys.forEach { peer.sends.remove(it) }
        val quietOuts = gone.keys.map { Output.Sent(p, it, false) }
        for ((i, s) in gone) for (seq in s.unacked.keys) c.lost(now, true, SeqId(i, seq))
        val resent = mutableListOf<Output<P>>()
        for ((i, s) in peer.sends) {
            for ((seq, bytes) in s.unacked) {
                val id = SeqId(i, seq)
                if (id !in late || room < bytes.size) continue
                val found = c.lost(now, false, id)
                resent.add(Output.Send(p, Packet.Data(i, seq, bytes)))
                room -= bytes.size
                if (!found) c.sent(now, id, bytes.size)
            }
        }
        // Resume from the transfer paused on the previous tick to prevent starvation.
        val order =
            peer.sends
                .tailMap(peer.nextTurn)
                .keys
                .toList() +
                peer.sends
                    .headMap(peer.nextTurn)
                    .keys
                    .toList()
        val fresh = mutableListOf<Output<P>>()
        var starved: TransferId? = null
        for (i in order) {
            if (room <= 0) {
                if (starved == null) starved = i
                continue
            }
            val s = peer.sends[i] ?: continue
            if (s.state != SendState.SENDING_DATA) continue
            while (true) {
                if (s.sentBytes >= s.size) {
                    s.state = SendState.FINISHING
                    break
                }
                if (room <= 0) break
                val size = minOf(peer.packetData.toLong(), room.toLong(), (s.size - s.sentBytes).toLong()).toInt()
                val bytes = s.source(s.sentBytes, size)
                val seq = s.nextSeq
                s.unacked[seq] = bytes
                s.nextSeq = (seq + 1) and 0xffff
                s.sentBytes += size.toULong()
                fresh.add(Output.Send(p, Packet.Data(i, seq, bytes)))
                room -= size
                c.sent(now, SeqId(i, seq), size)
            }
        }
        starved?.let { peer.nextTurn = it }
        return initOuts + quietOuts + resent + fresh
    }

    /** The peer left the group. End every transfer with it. */
    fun leave(p: P): List<Output<P>> {
        val peer = peers.remove(p) ?: return emptyList()
        return peer.sends.keys.map { Output.Sent(p, it, false) } +
            peer.receives.filter { !it.value.done }.map { Output.Received(p, it.key, false) }
    }

    /** Bytes held past gaps in receiving transfers. Tests check that peers can't make this grow. */
    val held: Int get() = peers.values.sumOf { peer -> peer.receives.values.sumOf { r -> r.pending.values.sumOf { it.size } } }

    /** Get the number of files we send or offer to the peer now. */
    fun sending(p: P): Int = peers[p]?.sends?.size ?: 0

    /** True if any transfer runs or waits to be taken. */
    val active: Boolean get() = peers.values.any { it.sends.isNotEmpty() || it.receives.isNotEmpty() || it.offers.isNotEmpty() }

    private companion object {
        /** We send INIT again after this many round trips without an answer. */
        const val INIT_RETRY = 16.0

        const val MAX_INITS = 8

        /**
         * Seconds of quiet before we give up on a transfer. We multiply this by
         * the number of transfers in the same direction with the peer, so that
         * they don't starve each other.
         */
        const val GIVE_UP_AFTER = 30.0

        /** Retention time in seconds for completed receive transfers to ack late packets. */
        const val LINGER_FOR = 2.0

        /** The number of recent packets that each ack repeats. */
        const val ACK_COUNT = 3

        /** The most packets that we keep past a gap in a receiving transfer. */
        const val MAX_AHEAD = 1024

        /** Half the range of sequence numbers. */
        const val SEQ_HALF = 0x8000
    }
}
