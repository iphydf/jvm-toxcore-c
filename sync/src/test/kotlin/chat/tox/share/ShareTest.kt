package chat.tox.share

import chat.tox.sync.Bytes
import chat.tox.sync.sha1
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private enum class Side { A, B, C }

private fun hex(h: String): Bytes = Bytes.fromHex(h) ?: error("Not hex: $h")

private fun resource(name: String): List<String> =
    ShareTest::class.java
        .getResourceAsStream("/share/$name")
        ?.use { it.readBytes().toString(Charsets.UTF_8) }
        ?.lines()
        ?.filter { it.isNotBlank() && !it.startsWith("#") }
        ?: error("No $name")

private val payload: Bytes = Bytes.of(ByteArray(300000) { (it % 251).toByte() })

private fun slice(
    b: Bytes,
    off: Long,
    n: Int,
): Bytes = b.slice(off.toInt(), minOf(b.size, off.toInt() + n))

class ShareTest {
    // Packets

    @Test
    fun `reads every packet Green-Sky's clients sent, and writes them back the same`() {
        val packets =
            resource("recorded.txt").map { line ->
                val (channel, h) = line.split(" ")
                (if (channel == "public") Channel.PUBLIC else Channel.PRIVATE) to hex(h)
            }
        assertTrue(packets.isNotEmpty())
        for ((channel, bytes) in packets) assertEquals(bytes, Packet.decode(channel, bytes)?.encode())
    }

    @Test
    fun `reads what it writes`() {
        val r = Random(42)

        fun bytes(n: Int = r.nextInt(0, 24)) = Bytes.of(r.nextBytes(n))

        fun kind() = FileKind(r.nextInt().toUInt())
        repeat(5000) {
            val p =
                when (r.nextInt(11)) {
                    0 -> Packet.Request(kind(), bytes())
                    1 -> Packet.Init(kind(), r.nextLong().toULong(), r.nextInt(256), bytes())
                    2 -> Packet.Init2(kind(), r.nextLong().toULong(), r.nextInt(256), r.nextInt(256), bytes())
                    3 -> Packet.InitAck(r.nextInt(256), r.nextInt(65536), r.nextInt(256))
                    4 -> Packet.Data(r.nextInt(256), r.nextInt(65536), bytes())
                    5 -> Packet.DataAck(r.nextInt(256), List(r.nextInt(5)) { r.nextInt(65536) })
                    6 -> Packet.Message(r.nextInt().toUInt(), kind(), bytes())
                    7 -> Packet.Have(kind(), bytes(), List(r.nextInt(5)) { r.nextInt().toUInt() })
                    8 -> Packet.Bitset(kind(), bytes(), r.nextInt().toUInt(), bytes())
                    9 -> Packet.HaveAll(kind(), bytes(r.nextInt(1, 24)))
                    else -> Packet.Announce(bytes())
                }
            val channel = if (p is Packet.Message) Channel.PUBLIC else Channel.PRIVATE
            assertEquals(p, Packet.decode(channel, p.encode()))
        }
    }

    @Test
    fun `reads a two-byte packet, and takes one that also reads as HAVE_ALL for one, as ngcext does`() {
        assertEquals(Packet.DataAck(7, emptyList()), Packet.decode(Channel.PRIVATE, hex("900507")))
        // A DATA packet in the two-byte form: 0x90, 0x04, transfer 7, sequence 1, data.
        assertEquals(Packet.HaveAll(FileKind(0x00010704u), hex("61")), Packet.decode(Channel.PRIVATE, hex("900407010061")))
    }

    @Test
    fun `rejects packets on a channel they can't come on`() {
        assertEquals(null, Packet.decode(Channel.PRIVATE, Packet.Message(1u, FileKind.SHA1_INFO, hex("00")).encode()))
        assertEquals(null, Packet.decode(Channel.PUBLIC, Packet.Data(1, 2, hex("00")).encode()))
        val request = Packet.Request(FileKind.SHA1_INFO, hex("00"))
        assertEquals(request, Packet.decode(Channel.PUBLIC, request.encode()))
    }

    @Test
    fun `fills in what older INIT_ACKs leave out`() {
        assertEquals(Packet.InitAck(5, 496, 0), Packet.decode(Channel.PRIVATE, hex("8a05")))
        assertEquals(Packet.InitAck(5, 0x0201, 0), Packet.decode(Channel.PRIVATE, hex("8a050102")))
        assertEquals(Packet.InitAck(5, 0x0201, 3), Packet.decode(Channel.PRIVATE, hex("8a05010203")))
    }

    @Test
    fun `rejects packets cut short or with a file ID longer than the packet`() {
        for (h in listOf("8c0501", "8e090000000100aa010203", "8e09000000ffffaa", "9009000000", "8901000000")) {
            assertEquals(null, Packet.decode(Channel.PRIVATE, hex(h)), h)
        }
    }

    // Info

    private val recordedInfo: Bytes get() = hex(resource("info.hex").last())

    @Test
    fun `reads the info totato sent, whose SHA1 is the file ID it announced`() {
        val i = assertNotNull(Info.decode(recordedInfo))
        assertEquals(
            listOf("payload.bin", "300000", "32768", "10"),
            listOf(String(i.name.toByteArray()), "${i.size}", "${i.chunkSize}", "${i.chunkCount}"),
        )
        assertEquals(hex("be44291f8b1a4b5fe99c7941e0a7b3cf8c9e6bdc"), sha1(recordedInfo))
        assertEquals(recordedInfo, i.encode())
    }

    @Test
    fun `picks the chunk size totato picked, and larger ones for larger files, as ngcft1 does`() {
        val i = assertNotNull(Info.decode(recordedInfo))
        assertEquals(i.chunkSize, Info.chunkSizeFor(i.size))
        assertEquals(300000 - 9 * 32768, i.chunkLength(9))
        assertEquals(32u * 1024u, Info.chunkSizeFor(512uL * 1024u))
        assertEquals(256u * 1024u, Info.chunkSizeFor(100uL * 1024u * 1024u))
        assertEquals(4u * 1024u * 1024u, Info.chunkSizeFor(3uL * 1024u * 1024u * 1024u))
    }

    @Test
    fun `rejects an info whose chunks don't cover its size`() {
        assertEquals(null, Info.decode(recordedInfo.slice(0, recordedInfo.size - 20)))
        assertEquals(null, Info.decode(recordedInfo.slice(0, recordedInfo.size - 1)))
    }

    // History

    @Test
    fun `reads the chatlog totato sent, and writes it back the same`() {
        val bytes = hex(resource("chatlog.hex").last())
        val entries = assertNotNull(History.decodeLog(bytes))
        assertEquals(7, entries.size)
        assertEquals(History.Body.Shared(FileKind.SHA1_INFO, hex("be44291f8b1a4b5fe99c7941e0a7b3cf8c9e6bdc")), entries[0].body)
        val texts = entries.mapNotNull { (it.body as? History.Body.Text)?.takeIf { b -> !b.action }?.text }
        for (t in listOf("third message", "second message", "hello from a")) assertContains(texts, t)
        assertEquals(bytes, History.encodeLog(entries))
    }

    @Test
    fun `reads the range of totato's request, and refuses one that ends before it starts`() {
        assertEquals(History.Range(1794316853u, 1794144053u), History.decodeRange(hex("351af36a000000003577f06a00000000")))
        assertEquals(null, History.decodeRange(hex("3577f06a00000000351af36a00000000")))
    }

    /**
     * Pass the packets of each side to the other, and tick both, for 10 s. [x]
     * starts with the outputs in [started]. Return the outputs of each side.
     */
    private fun exchange(
        x: Side,
        sx: Share<Side>,
        y: Side,
        sy: Share<Side>,
        started: List<Share.Output<Side>>,
    ): Pair<List<Share.Output<Side>>, List<Share.Output<Side>>> {
        val seenX = mutableListOf<Share.Output<Side>>()
        val seenY = mutableListOf<Share.Output<Side>>()
        var toY = started
        var toX = emptyList<Share.Output<Side>>()

        fun deliver(
            t: Double,
            from: Side,
            s: Share<Side>,
            outs: List<Share.Output<Side>>,
        ) = outs.flatMap { if (it is Share.Output.Send) s.receive(t, from, Channel.PRIVATE, it.packet.encode()) else emptyList() }
        for (n in 0..2000) {
            val t = n * 0.005
            val outY = deliver(t, x, sy, toY)
            val outX = deliver(t, y, sx, toX)
            val tickX = sx.tick(t)
            val tickY = sy.tick(t)
            seenX += outX + tickX
            seenY += outY + tickY
            toY = outX + tickX
            toX = outY + tickY
        }
        return seenX to seenY
    }

    @Test
    fun `asks a peer for the last two days, and gets the messages it sends back`() {
        val now = 1794316853uL
        val sent =
            listOf(
                History.Entry(17943168530u, Bytes.repeat(1, 32), 7u, History.Body.Text(false, "hi")),
                History.Entry(17943168520u, Bytes.repeat(2, 32), 8u, History.Body.Text(true, "waves")),
            )

        fun asker() = Share<Side>(0.0, 1369, Random(1)).let { it to it.requestHistory(now, Side.B) }
        val (a, asks) = asker()
        val (_, seenB) = exchange(Side.A, a, Side.B, Share(0.0, 1369, Random(2)), asks)
        assertEquals(
            listOf(History.lastTwoDays(now)),
            seenB
                .filterIsInstance<Share.Output.HistoryWanted<Side>>()
                .filter {
                    it.peer == Side.A
                }.map { it.range },
        )

        val (a2, _) = asker()
        val b2 = Share<Side>(0.0, 1369, Random(2))
        val answer = b2.answerHistory(0.0, Side.A, History.lastTwoDays(now), sent)
        val (_, seenA) = exchange(Side.B, b2, Side.A, a2, answer)
        assertEquals(listOf(sent), seenA.filterIsInstance<Share.Output.HistoryCame<Side>>().filter { it.peer == Side.B }.map { it.entries })
    }

    // Transfers

    /**
     * A simulated link. Lossy packets may be lost, sent twice, or come up to
     * [jitter] later than [delay]. Lossless packets always come, in order.
     */
    private data class Link(
        val delay: Double,
        val loss: Double,
        val twice: Double,
        val jitter: Double,
    )

    private fun sender(file: Bytes = payload): Pair<Transfers<Side>, List<Transfers.Output<Side>>> {
        val t = Transfers<Side>(0.0, 1369, Random(1))
        val (_, outs) =
            assertNotNull(
                t.start(
                    0.0,
                    Side.B,
                    FileKind(9u),
                    Bytes.repeat(7, 20),
                    file.size.toULong(),
                ) { off, n -> slice(file, off.toLong(), n) },
            )
        return t to outs
    }

    private fun taker(): Transfers<Side> =
        Transfers<Side>(0.0, 1369, Random(2)).also {
            it.receive(0.0, Side.A, Packet.Init(FileKind(9u), 300000u, 0, Bytes.repeat(7, 20)))
            it.accept(0.0, Side.A, 0)
        }

    /**
     * Send [file] from A to B, which takes every file offered. Tick both every
     * [step] until [end], or until the transfer is over. We drop the first copy
     * of the data packet [lostSeq].
     */
    private fun simulate(
        link: Link,
        step: Double,
        end: Double,
        file: Bytes = payload,
        lostSeq: Int? = null,
    ): List<Pair<Side, Transfers.Output<Side>>> {
        val (a, started) = sender(file)
        var dropping = lostSeq
        val transfers = mapOf(Side.A to a, Side.B to Transfers(0.0, 1369, Random(2)))
        val wire = mutableListOf<Triple<Double, Side, Packet>>()
        val outputs = mutableListOf<Pair<Side, Transfers.Output<Side>>>()
        val gen = Random(3)

        fun emit(
            now: Double,
            s: Side,
            o: Transfers.Output<Side>,
        ) {
            outputs.add(s to o)
            when (o) {
                is Transfers.Output.Send -> {
                    val p = assertNotNull(Packet.decode(Channel.PRIVATE, o.packet.encode()))
                    val lost = gen.nextDouble()
                    val dup = gen.nextDouble()
                    val late = gen.nextDouble() * link.jitter
                    val copies =
                        when {
                            p is Packet.Data && p.seq == dropping -> emptyList<Double>().also { dropping = null }
                            p.lossless -> listOf(now + link.delay)
                            lost < link.loss -> emptyList()
                            dup < link.twice -> listOf(now + link.delay + late, now + link.delay + late / 2)
                            else -> listOf(now + link.delay + late)
                        }
                    copies.forEach { wire.add(Triple(it, o.peer, p)) }
                }

                is Transfers.Output.Offered -> {
                    transfers.getValue(s).accept(now, o.peer, o.transfer).forEach { emit(now, s, it) }
                }

                else -> {}
            }
        }
        started.forEach { emit(0.0, Side.A, it) }
        var now = 0.0
        while (now <= end && outputs.none { it.second is Transfers.Output.Sent }) {
            val due = wire.filter { it.first <= now }.sortedBy { it.first }
            wire.removeAll(due)
            for ((_, to, p) in due) {
                transfers.getValue(to).receive(now, if (to == Side.A) Side.B else Side.A, p).forEach { emit(now, to, it) }
            }
            for (s in listOf(Side.A, Side.B)) transfers.getValue(s).tick(now).forEach { emit(now, s, it) }
            now += step
        }
        return outputs
    }

    private fun receivedBy(outputs: List<Pair<Side, Transfers.Output<Side>>>): Bytes =
        Bytes.concat(outputs.filter { it.first == Side.B }.mapNotNull { (it.second as? Transfers.Output.Got)?.bytes })

    private fun ended(outputs: List<Pair<Side, Transfers.Output<Side>>>) =
        outputs.filter { it.second is Transfers.Output.Sent || it.second is Transfers.Output.Received }

    @Test
    fun `sends a file whole over a link that keeps every packet`() {
        val r = simulate(Link(0.05, 0.0, 0.0, 0.0), 0.005, 30.0)
        assertEquals(payload, receivedBy(r))
        assertEquals(
            listOf(Side.B to Transfers.Output.Received(Side.A, 0, true), Side.A to Transfers.Output.Sent(Side.B, 0, true)),
            ended(r),
        )
    }

    @Test
    fun `sends a file whole when packets are lost, repeated and reordered`() {
        val r = simulate(Link(0.05, 0.1, 0.05, 0.03), 0.005, 120.0)
        assertEquals(payload, receivedBy(r))
        assertEquals(
            listOf(Side.B to Transfers.Output.Received(Side.A, 0, true), Side.A to Transfers.Output.Sent(Side.B, 0, true)),
            ended(r),
        )
    }

    @Test
    fun `sends a large file whole when an early packet is lost`() {
        val file = Bytes.of(ByteArray(3_000_000) { (it % 251).toByte() })
        val r = simulate(Link(0.05, 0.0, 0.0, 0.0), 0.005, 60.0, file, lostSeq = 5)
        assertEquals(
            listOf(Side.B to Transfers.Output.Received(Side.A, 0, true), Side.A to Transfers.Output.Sent(Side.B, 0, true)),
            ended(r),
        )
        assertEquals(file, receivedBy(r))
    }

    @Test
    fun `offers a file 8 times to a peer that never answers, then gives up`() {
        val (t, started) = sender()
        val outs = started + (1..300).flatMap { t.tick(it.toDouble()) }
        assertEquals(8, outs.count { it is Transfers.Output.Send && it.packet is Packet.Init })
        assertEquals(listOf(Transfers.Output.Sent(Side.B, 0, false)), outs.filterIsInstance<Transfers.Output.Sent<Side>>())
    }

    @Test
    fun `holds at most 1024 packets past a gap, whatever the peer sends`() {
        val t = taker()
        for (seq in 1..5000) t.receive(1.0, Side.A, Packet.Data(0, seq and 0xffff, Bytes.repeat(1, 1000)))
        assertEquals(1023 * 1000, t.held)
    }

    @Test
    fun `runs nothing once it declines an offer`() {
        val t = Transfers<Side>(0.0, 1369, Random(2))
        t.receive(0.0, Side.A, Packet.Init(FileKind(9u), 300000u, 0, Bytes.repeat(7, 20)))
        assertTrue(t.active)
        t.decline(Side.A, 0)
        assertEquals(false, t.active)
    }

    @Test
    fun `ends every transfer with a peer that leaves`() {
        assertEquals(listOf(Transfers.Output.Sent(Side.B, 0, false)), sender().first.leave(Side.B))
        assertEquals(listOf(Transfers.Output.Received(Side.A, 0, false)), taker().leave(Side.A))
    }

    // Swarm

    /**
     * Small enough that the payload has more chunks than a peer asks for at
     * once. Peers downloading together then have chunks that the other hasn't
     * asked for yet.
     */
    private val chunkSize = 8192

    private fun chunk(n: Int): Bytes = slice(payload, n.toLong() * chunkSize, chunkSize)

    private val count = (payload.size + chunkSize - 1) / chunkSize

    private val info =
        Info(Bytes.ofUtf8("hi"), payload.size.toULong(), chunkSize.toUInt(), Bytes.concat((0 until count).map { sha1(chunk(it)) }))

    private val fid get() = info.hash

    private val announced get() = Packet.Announce(Bytes.of(9, 0, 0, 0) + fid)

    private fun none() = Swarm<Side>(Random(0))

    /** Get the outputs of ticks at [times]. */
    private fun Swarm<Side>.ticks(times: Iterable<Int>) = times.flatMap { tick(it.toDouble()) }

    /** Take in the info as if A sent it to B. */
    private fun Swarm<Side>.learned() =
        apply {
            offered(Side.A, 0, FileKind.SHA1_INFO, info.hash, info.encode().size.toULong())
            got(Side.A, 0, info.encode())
            received(Side.A, 0, true)
        }

    private fun Swarm<Side>.gotChunk(
        n: Int,
        transfer: Int = n + 1,
    ): List<Swarm.Output<Side>> {
        offered(Side.A, transfer, FileKind.SHA1_CHUNK, info.chunks[n], chunk(n).size.toULong())
        got(Side.A, transfer, chunk(n))
        return received(Side.A, transfer, true)
    }

    /** One side of the group. [from] lists the peers that sent its chunks. */
    private class Node(
        val share: Share<Side>,
    ) {
        val stored = sortedMapOf<Int, Bytes>()
        val from = mutableListOf<Side>()
        var finished = false
    }

    /**
     * A shares [payload], and the [downloaders] download it once A's message
     * comes. Links have 50 ms delay and lose [loss] of the lossy packets.
     */
    private fun simulateSwarm(
        downloaders: List<Side>,
        loss: Double,
        end: Double,
    ): Map<Side, Node> {
        val sides = listOf(Side.A) + downloaders
        val nodes = sides.associateWith { Node(Share(0.0, 1369, Random(if (it == Side.A) 1 else it.ordinal + 10))) }
        val wire = mutableListOf<Pair<Double, Triple<Side, Side, Pair<Channel, Bytes>>>>()
        val gen = Random(3)

        fun send(
            now: Double,
            q: Side,
            to: Side,
            channel: Channel,
            p: Packet,
        ) {
            val lost = gen.nextDouble()
            if (!p.lossless && lost < loss) return
            if (p is Packet.Data) nodes.getValue(to).from.add(q)
            wire.add(now + 0.05 to Triple(q, to, channel to p.encode()))
        }

        fun output(
            now: Double,
            s: Side,
            o: Share.Output<Side>,
        ) {
            val n = nodes.getValue(s)
            when (o) {
                is Share.Output.Send -> {
                    send(now, s, o.peer, Channel.PRIVATE, o.packet)
                }

                is Share.Output.SendAll -> {
                    sides.filter { it != s }.forEach { send(now, s, it, Channel.PUBLIC, o.packet) }
                }

                is Share.Output.Shared -> {
                    n.share.download(o.peer, o.fid)
                }

                is Share.Output.Chunk -> {
                    n.stored[o.chunk] = o.bytes
                }

                is Share.Output.ChunkWanted -> {
                    n.share
                        .sendChunk(now, o.peer, o.fid, o.chunk, if (s == Side.A) chunk(o.chunk) else n.stored.getValue(o.chunk))
                        .forEach { output(now, s, it) }
                }

                is Share.Output.Finished -> {
                    n.finished = true
                }

                else -> {}
            }
        }
        nodes
            .getValue(Side.A)
            .share
            .share(1u, info)
            .forEach { output(0.0, Side.A, it) }
        var now = 0.0
        while (now <= end && !downloaders.all { nodes.getValue(it).finished }) {
            val due = wire.filter { it.first <= now }.sortedBy { it.first }
            wire.removeAll(due)
            for ((_, packet) in due) {
                val (q, s, cb) = packet
                nodes
                    .getValue(s)
                    .share
                    .receive(now, q, cb.first, cb.second)
                    .forEach { output(now, s, it) }
            }
            for (s in sides) {
                nodes
                    .getValue(s)
                    .share
                    .tick(now)
                    .forEach { output(now, s, it) }
            }
            now += 0.005
        }
        return nodes
    }

    @Test
    fun `downloads a shared file's info, then every chunk, checked`() {
        val r = simulateSwarm(listOf(Side.B), 0.0, 60.0)
        val b = r.getValue(Side.B)
        assertTrue(b.finished)
        assertEquals(payload, Bytes.concat(b.stored.values.toList()))
        val up =
            r
                .getValue(Side.A)
                .share
                .stats(0.0, fid)
                .totalUp
        val down = b.share.stats(0.0, fid).totalDown
        assertTrue(up >= down && down == payload.size.toULong(), "up $up, down $down")
    }

    @Test
    fun `downloads it whole when lossy packets are lost`() {
        val b = simulateSwarm(listOf(Side.B), 0.1, 120.0).getValue(Side.B)
        assertTrue(b.finished)
        assertEquals(payload, Bytes.concat(b.stored.values.toList()))
    }

    @Test
    fun `has peers downloading together swap chunks`() {
        val r = simulateSwarm(listOf(Side.B, Side.C), 0.0, 60.0)
        for (s in listOf(Side.B, Side.C)) {
            assertTrue(r.getValue(s).finished)
            assertEquals(
                payload,
                Bytes.concat(
                    r
                        .getValue(s)
                        .stored.values
                        .toList(),
                ),
            )
        }
        assertContains(r.getValue(Side.B).from, Side.C)
        assertContains(r.getValue(Side.C).from, Side.B)
    }

    @Test
    fun `tells a peer that announced the file, but has nothing, of each chunk it gets`() {
        val s = none().apply { download(Side.A, fid) }.learned()
        s.heard(Side.B, announced)
        assertContains(s.gotChunk(0, 1), Swarm.Output.Send(Side.B, Packet.Have(FileKind.SHA1_INFO, fid, listOf(0u))))
    }

    @Test
    fun `announces sooner when a peer joins`() {
        val out = Swarm.Output.SendAll<Side>(announced)

        fun started() = none().apply { download(Side.A, fid) }.also { it.tick(0.0) }
        assertEquals(false, out in started().tick(11.0))
        assertEquals(true, out in started().apply { joined(5.0) }.tick(11.0))
    }

    @Test
    fun `answers a PC1 announcement with what it has`() {
        assertEquals(
            listOf(Swarm.Output.Send(Side.B, Packet.HaveAll(FileKind.SHA1_INFO, fid))),
            none().apply { share(fid, info) }.heard(Side.B, announced),
        )
        val partial = none().apply { download(Side.A, fid) }.learned()
        partial.gotChunk(0)
        partial.gotChunk(2)
        assertEquals(
            listOf(Swarm.Output.Send(Side.B, Packet.Bitset(FileKind.SHA1_INFO, fid, 0u, Bytes.of(0xa0, 0, 0, 0, 0)))),
            partial.heard(Side.B, announced),
        )
    }

    @Test
    fun `announces a file it downloads, at once and then less and less often`() {
        val s = none().apply { download(Side.A, fid) }
        val out = Swarm.Output.SendAll<Side>(announced)
        assertEquals(listOf(0, 60, 180), (0..400 step 10).filter { out in s.tick(it.toDouble()) })
    }

    @Test
    fun `downloads by the info alone, from the peers that answer its announcement`() {
        val s = none().apply { fetch(info) }
        assertEquals(listOf(Swarm.Output.SendAll<Side>(announced)), s.tick(0.0))
        s.heard(Side.B, Packet.HaveAll(FileKind.SHA1_INFO, fid))
        val asks =
            s.ticks(listOf(1, 2, 3)).mapNotNull {
                ((it as? Swarm.Output.Send)?.packet as? Packet.Request)
                    ?.takeIf { r ->
                        r.kind ==
                            FileKind.SHA1_CHUNK
                    }?.id
            }
        assertTrue(asks.isNotEmpty() && asks.all { it in info.chunks })
    }

    @Test
    fun `asks for nothing of a paused file until it's fetched again`() {
        fun paused() =
            none().apply {
                fetch(info)
                heard(Side.B, Packet.HaveAll(FileKind.SHA1_INFO, fid))
                pause(fid)
            }
        assertEquals(emptyList(), paused().ticks(1..10).filter { (it as? Swarm.Output.Send)?.packet is Packet.Request })
        assertTrue(paused().apply { fetch(info) }.ticks(1..10).isNotEmpty())
    }

    @Test
    fun `gives a peer's request slots to the file of higher priority`() {
        val other =
            Info(
                Bytes.ofUtf8("ho"),
                info.size,
                info.chunkSize,
                Bytes.of(
                    info.hashes
                        .toByteArray()
                        .map { (it + 1).toByte() }
                        .toByteArray(),
                ),
            )
        val s = none()
        for (inf in listOf(other, info)) {
            s.fetch(inf)
            s.heard(Side.B, Packet.HaveAll(FileKind.SHA1_INFO, inf.hash))
        }
        s.prioritise(Priority.HIGHEST, other.hash)
        s.prioritise(Priority.LOWEST, info.hash)
        val asked =
            s.ticks(1..10).mapNotNull {
                ((it as? Swarm.Output.Send)?.packet as? Packet.Request)
                    ?.takeIf { r ->
                        r.kind ==
                            FileKind.SHA1_CHUNK
                    }?.id
            }
        assertEquals(5, asked.size)
        assertTrue(asked.all { it in other.chunks })
    }

    @Test
    fun `asks for chunks from where the client reads`() {
        val s =
            none().apply {
                fetch(info)
                heard(Side.B, Packet.HaveAll(FileKind.SHA1_INFO, fid))
                readFrom(20uL * info.chunkSize, fid)
            }
        assertContains(s.ticks(1..10).mapNotNull { ((it as? Swarm.Output.Send)?.packet as? Packet.Request)?.id }, info.chunks[20])
    }

    @Test
    fun `asks for the info of a few files at once`() {
        val s = none()
        for (n in 1..10) s.learn(Side.B, Bytes.repeat(n, 20))
        assertEquals(6, s.ticks(listOf(1)).count { ((it as? Swarm.Output.Send)?.packet as? Packet.Request)?.kind == FileKind.SHA1_INFO })
    }

    @Test
    fun `drops a chunk whose bytes don't match its SHA1`() {
        val s = none().apply { download(Side.A, fid) }.learned()
        assertTrue(s.offered(Side.A, 7, FileKind.SHA1_CHUNK, info.chunks[3], chunk(3).size.toULong()))
        s.got(Side.A, 7, Bytes.of(chunk(3).toByteArray().map { (it + 1).toByte() }.toByteArray()))
        assertEquals(emptyList(), s.received(Side.A, 7, true))
    }
}
