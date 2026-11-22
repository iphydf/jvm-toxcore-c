package chat.tox.share

import chat.tox.sync.Bytes
import chat.tox.sync.Json
import java.math.BigInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.fail

/**
 * Runs the shared conformance cases in `src/test/resources/share/conformance`.
 * `tools/update-share-conformance` copies them in. Passing them means that we
 * read packets and run transfers the same way as other implementations.
 */
class ShareConformanceTest {
    @Test
    fun codec() =
        cases(
            "codec",
            "packets" to ::packetCase,
            "infos" to ::infoCase,
            "chunk_sizes" to ::chunkSizeCase,
            "ranges" to ::rangeCase,
            "logs" to ::logCase,
        )

    @Test
    fun transfers() = cases("transfers", "cases" to ::transferCase)

    @Test
    fun swarm() = cases("swarm", "cases" to ::swarmCase)
}

/** Run the items of each list in the file. Each item returns the problems that it found. */
private fun cases(
    file: String,
    vararg lists: Pair<String, (Map<String, Any?>) -> List<String>>,
) {
    val text =
        ShareConformanceTest::class.java
            .getResourceAsStream(
                "/share/conformance/$file.json",
            )?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: fail("No $file.json in the resources")
    val json = Json.parse(text)
    val failed =
        lists.flatMap { (list, run) ->
            items(json[list]).mapNotNull { item ->
                val c = obj(item)
                val problems =
                    try {
                        run(c)
                    } catch (e: IllegalStateException) {
                        listOf("threw $e")
                    }
                if (problems.isEmpty()) null else "$file $list: ${c["name"] ?: c["size"]}\n" + problems.joinToString("\n")
            }
        }
    if (failed.isNotEmpty()) fail(failed.joinToString("\n\n"))
}

private fun problem(
    what: String,
    expected: Any?,
    actual: Any?,
): List<String> =
    if (expected ==
        actual
    ) {
        emptyList()
    } else {
        listOf("$what\n  expected ${Json.encode(expected)}\n  actual   ${Json.encode(actual)}")
    }

// JSON access

@Suppress("UNCHECKED_CAST")
private fun obj(v: Any?): Map<String, Any?> = v as? Map<String, Any?> ?: error("Not an object: $v")

private operator fun Any?.get(k: String): Any? = obj(this)[k]

private fun items(v: Any?): List<Any?> = v as? List<*> ?: error("Not a list: $v")

private fun text(v: Any?): String = v as? String ?: error("Not text: $v")

private fun num(v: Any?): BigInteger = v as? BigInteger ?: error("Not an integer: $v")

private fun int(v: Any?): Int = num(v).toInt()

private fun bytes(v: Any?): Bytes = Bytes.fromHex(text(v)) ?: error("Not hex: $v")

private fun n(v: Long): BigInteger = BigInteger.valueOf(v)

private fun n(v: Int): BigInteger = BigInteger.valueOf(v.toLong())

private fun n(v: UInt): BigInteger = BigInteger.valueOf(v.toLong())

private fun n(v: ULong): BigInteger = BigInteger(v.toString())

private fun tagged(
    tag: String,
    vararg fields: Pair<String, Any?>,
): Map<String, Any?> = mapOf(tag to mapOf(*fields))

// Codec

private fun packetCase(c: Map<String, Any?>): List<String> {
    val channel =
        when (val ch = text(c["channel"])) {
            "public" -> Channel.PUBLIC
            "private" -> Channel.PRIVATE
            else -> error("Unknown channel $ch")
        }
    val bytes = bytes(c["bytes"])
    val decoded = Packet.decode(channel, bytes)
    return problem("packet", c["packet"], decoded?.let(::packetJson)) +
        problem("round_trip", c["round_trip"], decoded?.encode() == bytes)
}

private fun packetJson(p: Packet): Map<String, Any?> =
    when (p) {
        is Packet.Request -> {
            tagged("request", "kind" to n(p.kind.kind), "id" to p.id.hex())
        }

        is Packet.Init -> {
            tagged("init", "kind" to n(p.kind.kind), "size" to n(p.size), "transfer" to n(p.transfer), "id" to p.id.hex())
        }

        is Packet.Init2 -> {
            tagged(
                "init2",
                "kind" to n(p.kind.kind),
                "size" to n(p.size),
                "transfer" to n(p.transfer),
                "flags" to n(p.flags),
                "id" to p.id.hex(),
            )
        }

        is Packet.InitAck -> {
            tagged("init_ack", "transfer" to n(p.transfer), "max_data" to n(p.maxData), "flags" to n(p.flags))
        }

        is Packet.Data -> {
            tagged("data", "transfer" to n(p.transfer), "seq" to n(p.seq), "data" to p.data.hex())
        }

        is Packet.DataAck -> {
            tagged("data_ack", "transfer" to n(p.transfer), "seqs" to p.seqs.map(::n))
        }

        is Packet.Message -> {
            tagged("message", "message_id" to n(p.messageId), "kind" to n(p.kind.kind), "id" to p.id.hex())
        }

        is Packet.Have -> {
            tagged("have", "kind" to n(p.kind.kind), "id" to p.id.hex(), "chunks" to p.chunks.map(::n))
        }

        is Packet.Bitset -> {
            tagged("bitset", "kind" to n(p.kind.kind), "id" to p.id.hex(), "first" to n(p.first), "bits" to p.bits.hex())
        }

        is Packet.HaveAll -> {
            tagged("have_all", "kind" to n(p.kind.kind), "id" to p.id.hex())
        }

        is Packet.Announce -> {
            tagged("announce", "id" to p.id.hex())
        }
    }

private fun packetFrom(v: Any?): Packet {
    val (tag, f) = obj(v).entries.single()

    fun kind() = FileKind(num(f["kind"]).toLong().toUInt())

    fun id() = bytes(f["id"])
    return when (tag) {
        "request" -> Packet.Request(kind(), id())
        "init" -> Packet.Init(kind(), num(f["size"]).toLong().toULong(), int(f["transfer"]), id())
        "init2" -> Packet.Init2(kind(), num(f["size"]).toLong().toULong(), int(f["transfer"]), int(f["flags"]), id())
        "init_ack" -> Packet.InitAck(int(f["transfer"]), int(f["max_data"]), int(f["flags"]))
        "data" -> Packet.Data(int(f["transfer"]), int(f["seq"]), bytes(f["data"]))
        "data_ack" -> Packet.DataAck(int(f["transfer"]), items(f["seqs"]).map(::int))
        "message" -> Packet.Message(num(f["message_id"]).toLong().toUInt(), kind(), id())
        "have" -> Packet.Have(kind(), id(), items(f["chunks"]).map { num(it).toLong().toUInt() })
        "bitset" -> Packet.Bitset(kind(), id(), num(f["first"]).toLong().toUInt(), bytes(f["bits"]))
        "have_all" -> Packet.HaveAll(kind(), id())
        "announce" -> Packet.Announce(id())
        else -> error("Unknown packet $tag")
    }
}

private fun infoJson(i: Info): Map<String, Any?> =
    mapOf("name" to i.name.hex(), "size" to n(i.size), "chunk_size" to n(i.chunkSize), "chunks" to i.chunks.map(Bytes::hex))

private fun infoCase(c: Map<String, Any?>): List<String> {
    val bytes = bytes(c["bytes"])
    val decoded = Info.decode(bytes)
    return problem("info", c["info"], decoded?.let(::infoJson)) +
        problem("id", c["id"], decoded?.hash?.hex()) +
        problem("round_trip", c["round_trip"], decoded?.encode() == bytes)
}

private fun chunkSizeCase(c: Map<String, Any?>): List<String> =
    problem("chunk_size", c["chunk_size"], n(Info.chunkSizeFor(num(c["size"]).toLong().toULong())))

private fun rangeCase(c: Map<String, Any?>): List<String> {
    val bytes = bytes(c["bytes"])
    val decoded = History.decodeRange(bytes)
    return problem("range", c["range"], decoded?.let { mapOf("newest" to n(it.newest), "oldest" to n(it.oldest)) }) +
        problem("round_trip", c["round_trip"], decoded?.encode() == bytes)
}

private fun logCase(c: Map<String, Any?>): List<String> {
    val bytes = bytes(c["bytes"])
    val decoded = History.decodeLog(bytes)
    return problem("log", c["log"], decoded?.map(::entryJson)) +
        problem("round_trip", c["round_trip"], decoded?.let(History::encodeLog) == bytes)
}

private fun entryJson(e: History.Entry): Map<String, Any?> =
    mapOf(
        "time" to n(e.time),
        "peer" to e.peer.hex(),
        "message_id" to n(e.messageId),
        "body" to
            when (val b = e.body) {
                is History.Body.Text -> tagged("text", "action" to b.action, "text" to b.text)
                is History.Body.Shared -> tagged("shared", "kind" to n(b.kind.kind), "id" to b.id.hex())
            },
    )

// Transfers

/** The peer of every case. */
private const val PEER = 0

/** Data per lossy group packet. This is the largest custom packet minus 4 bytes. */
private const val MAX_DATA = 1369

private fun transferCase(c: Map<String, Any?>): List<String> {
    val t = Transfers<Int>(0.0, MAX_DATA, Random(0))
    return steps(c) { joined(run(t, it)).map(::outputJson) }
}

/** Run the steps of a case. Steps with `out` check the outputs. */
private fun steps(
    c: Map<String, Any?>,
    run: (Map<String, Any?>) -> List<Any?>,
): List<String> =
    items(c["steps"]).withIndex().flatMap { (i, s) ->
        val step = obj(s)
        val outs = run(step)
        if ("out" in step) problem("step ${i + 1}: out", step["out"], outs) else emptyList()
    }

private fun run(
    t: Transfers<Int>,
    step: Map<String, Any?>,
): List<Transfers.Output<Int>> {
    val at = (step["at"] as? Number)?.toDouble() ?: error("No time: $step")
    return when (val action = (step.keys - setOf("at", "out", "seqs")).singleOrNull()) {
        "receive" -> {
            val packet = packetFrom(step["receive"])
            val seqs = step["seqs"]?.let { items(it).map(::int) }
            when {
                seqs == null -> {
                    t.receive(at, PEER, packet)
                }

                packet is Packet.Data -> {
                    val (first, last) = seqs
                    (first..last).flatMap { t.receive(at, PEER, packet.copy(seq = it)) }
                }

                else -> {
                    error("Only a data packet takes seqs")
                }
            }
        }

        "start" -> {
            val f = step["start"]
            val data = bytes(f["data"])
            t
                .start(at, PEER, FileKind(num(f["kind"]).toLong().toUInt()), bytes(f["id"]), data.size.toULong()) { off, len ->
                    data.slice(off.toInt(), off.toInt() + len)
                }?.second ?: emptyList()
        }

        "accept" -> {
            t.accept(at, PEER, int(step["accept"]))
        }

        "decline" -> {
            t.decline(PEER, int(step["decline"]))
            emptyList()
        }

        "tick" -> {
            t.tick(at)
        }

        "leave" -> {
            t.leave(PEER)
        }

        else -> {
            error("A step does one thing, not ${step.keys}")
        }
    }
}

/** Join pieces of data that follow each other into one piece. */
private fun joined(outs: List<Transfers.Output<Int>>): List<Transfers.Output<Int>> =
    outs.fold(emptyList()) { done, o ->
        val last = done.lastOrNull()
        if (last is Transfers.Output.Got && o is Transfers.Output.Got && last.transfer == o.transfer &&
            o.offset == last.offset + last.bytes.size.toULong()
        ) {
            done.dropLast(1) + last.copy(bytes = last.bytes + o.bytes)
        } else {
            done + o
        }
    }

private fun outputJson(o: Transfers.Output<Int>): Map<String, Any?> =
    when (o) {
        is Transfers.Output.Send -> {
            mapOf("send" to packetJson(o.packet))
        }

        is Transfers.Output.Offered -> {
            tagged(
                "offered",
                "transfer" to n(o.transfer),
                "kind" to n(o.kind.kind),
                "id" to o.id.hex(),
                "size" to n(o.size),
            )
        }

        is Transfers.Output.Got -> {
            tagged("got", "transfer" to n(o.transfer), "offset" to n(o.offset), "data" to o.bytes.hex())
        }

        is Transfers.Output.Received -> {
            tagged("received", "transfer" to n(o.transfer), "ok" to o.ok)
        }

        is Transfers.Output.Sent -> {
            tagged("sent", "transfer" to n(o.transfer), "ok" to o.ok)
        }
    }

// Swarm

private fun swarmCase(c: Map<String, Any?>): List<String> {
    val w = Swarm<String>(Random(0))
    return steps(c) { swarmStep(w, it) }
}

private fun swarmStep(
    w: Swarm<String>,
    step: Map<String, Any?>,
): List<Any?> {
    val at = (step["at"] as? Number)?.toDouble() ?: error("No time: $step")

    fun info(key: String) = Info.decode(bytes(step[key])) ?: error("Not an info")
    return when (val action = (step.keys - setOf("at", "out")).singleOrNull()) {
        "download", "learn" -> {
            val f = step[action]
            if (action == "download") w.download(text(f["peer"]), bytes(f["id"])) else w.learn(text(f["peer"]), bytes(f["id"]))
            emptyList()
        }

        "fetch" -> {
            w.fetch(info("fetch"))
            emptyList()
        }

        "share" -> {
            val inf = info("share")
            w.share(inf.hash, inf)
            emptyList()
        }

        "pause" -> {
            w.pause(bytes(step["pause"]))
            emptyList()
        }

        "heard" -> {
            w.heard(text(step["heard"]["peer"]), packetFrom(step["heard"]["packet"])).map(::swarmJson)
        }

        "wants" -> {
            val wanted = w.wants(packetFrom(step["wants"]))
            listOf(mapOf("wants" to wanted?.let { (fid, chunk) -> mapOf("id" to fid.hex(), "chunk" to chunk?.let(::n)) }))
        }

        "offered" -> {
            val f = step["offered"]
            val taken =
                w.offered(
                    text(f["peer"]),
                    int(f["transfer"]),
                    FileKind(num(f["kind"]).toLong().toUInt()),
                    bytes(f["id"]),
                    num(f["size"]).toLong().toULong(),
                )
            listOf(mapOf("take" to taken))
        }

        "got" -> {
            val f = step["got"]
            w.got(text(f["peer"]), int(f["transfer"]), bytes(f["data"]))
            emptyList()
        }

        "received" -> {
            val f = step["received"]
            w.received(text(f["peer"]), int(f["transfer"]), f["ok"] as? Boolean ?: error("Not a flag")).map(::swarmJson)
        }

        "tick" -> {
            w.tick(at).map(::swarmJson)
        }

        "joined" -> {
            w.joined(at)
            emptyList()
        }

        "leave" -> {
            w.leave(text(step["leave"]))
            emptyList()
        }

        else -> {
            error("A step does one thing, not ${step.keys}")
        }
    }
}

private fun swarmJson(o: Swarm.Output<String>): Map<String, Any?> =
    when (o) {
        is Swarm.Output.Send -> tagged("send", "peer" to o.peer, "packet" to packetJson(o.packet))
        is Swarm.Output.SendAll -> mapOf("send_all" to packetJson(o.packet))
        is Swarm.Output.Learned -> tagged("learned", "id" to o.fid.hex(), "info" to infoJson(o.info))
        is Swarm.Output.Chunk -> tagged("chunk", "id" to o.fid.hex(), "index" to n(o.chunk), "data" to o.bytes.hex())
        is Swarm.Output.Finished -> tagged("finished", "id" to o.fid.hex())
    }
