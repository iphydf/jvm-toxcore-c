package chat.tox.sync

import kotlin.system.measureNanoTime

private enum class Tier { Small, Medium, Large }

private data class Metrics(
    val wireBytes: Int,
    val maxMsg: Int,
    val rounds: Int,
    val eventsSent: Int,
)

private fun key32(
    tag: Int,
    n: Int,
): Bytes =
    Bytes.of(
        ByteArray(32).also {
            it[0] = tag.toByte()
            it[1] = (n / 256).toByte()
            it[2] = (n % 256).toByte()
        },
    )

private fun pkOf(
    tag: Int,
    n: Int,
) = PublicKey(key32(tag, n))

private val homePk = pkOf(0x01, 0)
private val acctG = GraphId.account(homePk)

private fun friendG(i: Int) = GraphId.friend(homePk, pkOf(0x10, i))

private fun devPk(i: Int) = pkOf(0x30, i)

private fun buildHome(
    nAcct: Int,
    nChats: Int,
    nMsgs: Int,
): EventStore {
    val store = EventStore()
    for (i in 0 until nAcct) {
        val c =
            when (i % 4) {
                0 -> Content.Fact(Subject.Account, Value.Name("User $i"))
                1 -> Content.Fact(Subject.Friend(pkOf(0x10, i % maxOf(1, nChats))), Value.Name("Friend $i"))
                2 -> Content.ReadUpTo(friendG(i % maxOf(1, nChats)), EventId(key32(0x40, i)), i.toULong())
                else -> Content.Fact(Subject.Account, Value.StatusMessage("Status $i"))
            }
        store.create(acctG, homePk, (i + 1).toLong(), c)
    }
    for (c in 0 until nChats) {
        val g = friendG(c)
        val fp = pkOf(0x10, c)
        for (m in 0 until nMsgs) {
            val author = if (m % 2 == 0) homePk else fp
            val msg = Bytes.of("chat-$c-msg-$m-payload".encodeToByteArray())
            val content =
                if (m % 2 == 0) {
                    Content.Send("Me", msg, MessageKind.NORMAL)
                } else {
                    Content.Received(null, "Friend", msg, MessageKind.NORMAL)
                }
            store.create(g, author, (1000 + c * 10000 + m).toLong(), content)
        }
    }
    return store
}

private fun converse(
    home: EventStore,
    replica: Replica,
    start: List<SessionMessage>,
): Metrics {
    var toReplica = start
    var wire = 0
    var maxMsg = 0
    var rounds = 0
    var eventsSent = 0

    fun record(msg: SessionMessage) {
        val len = msg.encode().size
        wire += len
        if (len > maxMsg) maxMsg = len
        if (msg is SessionMessage.Events) eventsSent += msg.events.size
    }
    repeat(2000) {
        if (toReplica.isEmpty()) return Metrics(wire, maxMsg, rounds, eventsSent)
        rounds++
        val next = mutableListOf<SessionMessage>()
        for (msg in toReplica) {
            record(msg)
            for (r in replica.received(msg)) {
                record(r)
                if (r is SessionMessage.Events) {
                    r.events.forEach { home.insert(it) }
                } else {
                    next.addAll(Session.answer(home, r))
                }
            }
        }
        toReplica = next
    }
    return Metrics(wire, maxMsg, rounds, eventsSent)
}

private fun runFreshPair(tier: Tier): Pair<Metrics, String> {
    val (na, nc, nm) =
        when (tier) {
            Tier.Small -> Triple(10, 5, 20)
            Tier.Medium -> Triple(200, 40, 80)
            Tier.Large -> Triple(1000, 100, 100)
        }
    val home = buildHome(na, nc, nm)
    val rep = Replica.of(devPk(1), homePk, EventStore())
    val m = converse(home, rep, listOf(SessionMessage.hello, Session.summary(home)))
    val ok = rep.caughtUp && home.countIn(acctG) == rep.kept!!.countIn(acctG)
    return m to if (ok) "OK" else "FAIL"
}

private fun runReconnectDelta(tier: Tier): Pair<Metrics, String> {
    val (nc, nm, delta) =
        when (tier) {
            Tier.Small -> Triple(10, 30, 5)
            Tier.Medium -> Triple(50, 80, 20)
            Tier.Large -> Triple(200, 100, 50)
        }
    val home = buildHome(20, nc, nm)
    val rep = Replica.of(devPk(1), homePk, EventStore())
    converse(home, rep, listOf(SessionMessage.hello, Session.summary(home)))
    rep.offline()
    for (i in 0 until delta) {
        home.create(
            friendG(0),
            pkOf(0x10, 0),
            (900_000 + i).toLong(),
            Content.Received(null, "Friend", Bytes.of("new-$i".encodeToByteArray()), MessageKind.NORMAL),
        )
    }
    val m = converse(home, rep, listOf(SessionMessage.hello, Session.summary(home)))
    val ok = rep.caughtUp && m.eventsSent <= delta + 5
    return m to if (ok) "OK" else "FAIL"
}

private fun runDiamondDag(tier: Tier): Pair<Metrics, String> {
    val depth =
        when (tier) {
            Tier.Small -> 30
            Tier.Medium -> 150
            Tier.Large -> 500
        }
    val g = friendG(0)
    val dp = devPk(1)
    val home = EventStore()
    var prev = home.create(g, homePk, 1, Content.Send("Me", Bytes.of("root".encodeToByteArray()), MessageKind.NORMAL)).first
    for (i in 0 until depth) {
        val t = (2 + i * 3).toLong()
        val pr = home.lookup(prev)!!.rank
        val lId =
            home
                .insert(
                    Event(g, homePk, listOf(prev), pr + 1u, t, Content.Send("Me", Bytes.of("L$i".encodeToByteArray()), MessageKind.NORMAL))
                        .encode(),
                ).getOrThrow()
        val rId =
            home
                .insert(
                    Event(
                        g,
                        dp,
                        listOf(prev),
                        pr + 1u,
                        t + 1,
                        Content.Send("Dev1", Bytes.of("R$i".encodeToByteArray()), MessageKind.NORMAL),
                    ).encode(),
                ).getOrThrow()
        prev =
            home
                .insert(
                    Event(
                        g,
                        homePk,
                        listOf(lId, rId),
                        pr + 2u,
                        t + 2,
                        Content.Send("Me", Bytes.of("M$i".encodeToByteArray()), MessageKind.NORMAL),
                    ).encode(),
                ).getOrThrow()
    }
    val expected = 1 + 3 * depth
    val walked = home.ancestors(listOf(prev), expected + 10)
    val ordered = home.displayOrder(g)
    val rep = Replica.of(dp, homePk, EventStore())
    val m = converse(home, rep, listOf(SessionMessage.hello, Session.summary(home)))
    val ok = rep.caughtUp && walked.size == expected - 1 && ordered.size == expected
    return m to if (ok) "OK" else "FAIL"
}

private fun runColdFold(tier: Tier): Pair<Metrics, String> {
    val (na, nc, nm) =
        when (tier) {
            Tier.Small -> Triple(200, 10, 80)
            Tier.Medium -> Triple(2000, 20, 400)
            Tier.Large -> Triple(10000, 40, 1000)
        }
    val src = buildHome(na, nc, nm)
    val raw = mutableListOf<Bytes>()
    for (g in src.graphIds) {
        for ((id, _) in src.displayOrder(g)) {
            src.bytesOf(id)?.let { raw.add(it) }
        }
    }
    val reloaded = EventStore()
    for (b in raw) reloaded.insert(b)
    val acct = AccountState.of(acctG, reloaded)
    var chatOrders = 0
    for (c in 0 until nc) chatOrders += reloaded.displayOrder(friendG(c)).size
    val ok = acct.facts.all() == AccountState.of(acctG, src).facts.all() && chatOrders == nc * nm
    return Metrics(raw.sumOf { it.size }, 0, 1, raw.size) to if (ok) "OK" else "FAIL"
}

fun main() {
    println("| scenario | tier | wire_bytes | max_msg | rounds | events | time_ms | status |")
    println("| --- | --- | ---: | ---: | ---: | ---: | ---: | --- |")
    val scenarios: List<Pair<String, (Tier) -> Pair<Metrics, String>>> =
        listOf(
            "fresh-pair" to ::runFreshPair,
            "reconnect-delta" to ::runReconnectDelta,
            "diamond-dag" to ::runDiamondDag,
            "cold-fold" to ::runColdFold,
        )
    for ((name, f) in scenarios) {
        for (tier in Tier.entries) {
            lateinit var res: Pair<Metrics, String>
            val ns = measureNanoTime { res = f(tier) }
            val (m, status) = res
            println(
                "| $name | $tier | ${m.wireBytes} | ${m.maxMsg} | ${m.rounds} | ${m.eventsSent} | ${"%.1f".format(ns / 1e6)} | $status |",
            )
        }
    }
}
