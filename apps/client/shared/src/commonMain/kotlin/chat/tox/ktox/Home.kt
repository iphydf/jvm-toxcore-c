package chat.tox.ktox

import chat.tox.sync.AccountState
import chat.tox.sync.BlobId
import chat.tox.sync.Bytes
import chat.tox.sync.Content
import chat.tox.sync.Event
import chat.tox.sync.EventId
import chat.tox.sync.Facts
import chat.tox.sync.Frame
import chat.tox.sync.GraphId
import chat.tox.sync.Index
import chat.tox.sync.PublicKey
import chat.tox.sync.ReadMark
import chat.tox.sync.Session
import chat.tox.sync.SessionMessage
import chat.tox.sync.Subject
import chat.tox.sync.Value
import chat.tox.sync.isWishable

/**
 * The account of a profile that runs its Tox instance here. This device is the home of the other devices. We turn Tox
 * activity into events for the devices to sync, and the client carries out the events that the devices write. [send]
 * queues messages for a device on the Tox thread.
 */
internal class Home(
    val account: PublicKey,
    private val store: Store,
    private val send: (PublicKey, List<SessionMessage>) -> Unit,
) {
    val graph: GraphId = GraphId.account(account)
    val index: Index = store.eventIndex()

    /** The account state, folded from its events. [folded] is the rank and ID of the last event folded in. */
    var state = AccountState()
        private set
    private var folded: Pair<ULong, EventId>? = null

    private class DeviceSession(
        val frames: Frame.Reassembler = Frame.Reassembler(),
        /** True after a Hello from a device that syncs accounts. */
        var on: Boolean = false,
        /** We buffer device events here until parent events arrive. */
        val waiting: MutableList<Bytes> = mutableListOf(),
        /** The events that we asked for. If we can't take one, we don't ask again. */
        val asked: MutableSet<EventId> = mutableSetOf(),
    )

    /** Sessions with the devices online now. */
    private val sessions = HashMap<PublicKey, DeviceSession>()

    /** The pairing code for a new device and its expiry time. */
    private var pairing: Pair<String, Long>? = null

    /** The live facts that we last sent to the devices in session. */
    private var live = Facts()

    /** Monotonic read-up-to marks per chat, exchanged via [SessionMessage.Read]. */
    val readMarks = HashMap<GraphId, Pair<ULong, EventId>>()

    init {
        refold()
        readMarks.putAll(state.read)
        Session.mergeRead(store.readMarks(), readMarks)
    }

    /** Merge the [marks] and save them. Return only the new ones. */
    private fun advance(marks: List<ReadMark>): List<ReadMark> = Session.mergeRead(marks, readMarks).also(store::addReadMarks)

    /** Highest known read rank for [graph] (from both legacy `ReadUpTo` and live `Read`). */
    fun readRank(graph: GraphId): ULong? = listOfNotNull(state.read[graph]?.first, readMarks[graph]?.first).maxOrNull()

    /** Advance local read marks on the home and broadcast to active device sessions. */
    fun markRead(marks: List<ReadMark>) {
        val advanced = advance(marks)
        if (advanced.isEmpty()) return
        val batches = Session.readBatches(advanced)
        for (pk in inSession) send(pk, batches)
    }

    /** The devices of the account. After the first pairing, this includes the home itself. */
    val devices: Map<PublicKey, String> get() = state.devices

    fun isDevice(pk: PublicKey) = pk != account && pk in state.devices

    val inSession: List<PublicKey> get() = sessions.filterValues { it.on }.keys.toList()

    /** Write an event after every head of [graph], and send it to the devices in session. */
    fun write(
        graph: GraphId,
        content: Content,
        time: Long = now(),
    ): EventId {
        val (i, _) = index.create(graph, account, time, content)
        taken()
        return i
    }

    /** Store the new events of the index, apply them to the account, and push them to the devices. */
    private fun taken() {
        val added = index.added()
        index.withoutAdded()
        if (added.isEmpty()) return
        store.addEvents(added)
        val mine = added.filter { it.second.graph == graph }.sortedWith(compareBy({ it.second.rank }, { it.first }))
        val top = folded
        if (top == null || mine.all { compareValuesBy(it.second.rank to it.first, top, { p -> p.first }, { p -> p.second }) > 0 }) {
            mine.forEach { (i, e, _) -> fold(i, e) }
        } else {
            refold()
        }
        for ((pk, session) in sessions) {
            if (!session.on) continue
            val theirs = added.filter { it.second.author != pk }.map { it.third }
            if (theirs.isNotEmpty()) send(pk, Session.batches(theirs))
        }
    }

    private fun refold() {
        state = AccountState()
        folded = null
        for (e in store.eventsByRank(graph)) fold(e.id, e.event)
    }

    private fun fold(
        i: EventId,
        e: Event,
    ) {
        state.apply(i, e.content)
        folded = e.rank to i
    }

    /** Make a new pairing code, valid for [PAIRING_MS]. */
    fun newPairing(): String {
        val code = randomHex(PAIRING_CODE_SIZE).lowercase()
        pairing = code to now() + PAIRING_MS
        return code
    }

    /** Return true if a friend request [message] carries our pairing code. The code works once. */
    fun pairs(message: String): Boolean {
        val (code, until) = pairing ?: return false
        if (message != "pair:$code" || now() > until) return false
        pairing = null
        return true
    }

    /** Record [pk] as a device of the account, named [name]. */
    fun named(
        pk: PublicKey,
        name: String,
    ) {
        if (state.devices[pk] != name) write(graph, Content.Device(pk, name))
    }

    fun online(pk: PublicKey) {
        // Tox also reports online when a device switches between TCP and UDP.
        if (pk in sessions) return
        sessions[pk] = DeviceSession()
        send(pk, listOf(SessionMessage.hello))
    }

    fun offline(pk: PublicKey) {
        sessions.remove(pk)
    }

    /** A device message that the client handles. */
    sealed class Taken {
        /** List of accepted device events in ascending rank order. */
        data class Events(
            val events: List<Pair<EventId, Event>>,
        ) : Taken()

        data class WantBlob(
            val blob: BlobId,
        ) : Taken()

        data class NoBlob(
            val blob: BlobId,
        ) : Taken()

        data class Call(
            val call: SessionMessage.Call,
        ) : Taken()

        data class Read(
            val marks: List<ReadMark>,
        ) : Taken()
    }

    /** Take a packet from a device. We ignore packets from anyone else, as only devices have sessions. */
    fun received(
        pk: PublicKey,
        packet: ByteArray,
    ): Taken? {
        val session = sessions[pk]?.takeIf { isDevice(pk) } ?: return null
        val bytes = session.frames.push(Bytes.of(packet)).getOrNull() ?: return null
        val message = SessionMessage.decode(bytes).getOrNull() ?: return null
        if (message is SessionMessage.Hello) {
            // We receive another Hello if the device reconnected before Tox
            // noticed.
            val on = SessionMessage.syncsAccounts(message.features)
            send(pk, listOfNotNull(SessionMessage.hello.takeIf { on && session.on }))
            session.on = on
            if (on) {
                val readMsgs =
                    Session.readBatches(
                        readMarks.entries
                            .sortedBy { it.key.bytes }
                            .map { (g, v) -> ReadMark(g, v.first, v.second) },
                    )
                send(pk, listOf(Session.summaryOf(index.allHeads())) + Session.factBatches(live.all(), true) + readMsgs)
            }
            return null
        }
        if (!session.on) return null
        val read = Session.reading(message)
        return when {
            message is SessionMessage.Events -> {
                take(pk, session, message.events)
            }

            message is SessionMessage.WantBlob -> {
                Taken.WantBlob(message.blob)
            }

            message is SessionMessage.NoBlob -> {
                Taken.NoBlob(message.blob)
            }

            message is SessionMessage.Call -> {
                Taken.Call(message)
            }

            message is SessionMessage.Read -> {
                val advanced = advance(message.marks)
                if (advanced.isNotEmpty()) {
                    val batches = Session.readBatches(advanced)
                    for (other in inSession) if (other != pk) send(other, batches)
                    Taken.Read(advanced)
                } else {
                    null
                }
            }

            read != null -> {
                null.also { send(pk, store.answer(read)) }
            }

            else -> {
                null.also { send(pk, Session.headsAnswer(index.allHeads(), index::member, message)) }
            }
        }
    }

    /** Take allowed device events once all parents are here, and ask for missing parents. */
    private fun take(
        pk: PublicKey,
        session: DeviceSession,
        incoming: List<Bytes>,
    ): Taken.Events {
        var pending =
            (session.waiting + incoming)
                .mapNotNull { bytes -> Event.decode(bytes).getOrNull()?.let { Triple(EventId.of(bytes), it, bytes) } }
                .filter { (i, e, _) -> e.author == pk && !index.member(i) }
                .distinctBy { it.first }
                .sortedBy { it.second.rank }
        session.waiting.clear()
        val took = mutableListOf<Pair<EventId, Event>>()
        while (true) {
            // Inserting an event may unblock queued child events.
            val ready =
                pending.firstOrNull { (_, e, _) ->
                    allowed(pk, e) && e.parents.all(index::member) && (e.parents.isNotEmpty() || e.rank == 0uL)
                } ?: break
            pending = pending - ready
            if (index.insert(ready.third).isSuccess) {
                took.add(ready.first to ready.second)
                taken()
            }
        }
        val held = pending.filter { (_, e, _) -> allowed(pk, e) }
        session.waiting.addAll(held.map { it.third })
        val lacking = held.flatMap { it.second.parents }.filter { !index.member(it) && session.asked.add(it) }
        send(pk, Session.want(lacking))
        return Taken.Events(took)
    }

    /**
     * Return true if the device [pk] may write [e]. We also keep account events for chats that are gone, because later
     * events build on them.
     */
    private fun allowed(
        pk: PublicKey,
        e: Event,
    ): Boolean {
        val friendChats =
            state.friends
                .filterValues { it.wanted }
                .keys
                .map { GraphId.friend(account, it) }
                .toSet()
        val chats = state.joinedChats.map(GraphId::chat).toSet()
        // A device may send to a chat after we left it or got kicked. Those messages and files wait until we join the
        // chat again.
        val wereIn = state.facts.all().mapNotNull { (s, v) -> if (s is Subject.Chat && v is Value.Joined) GraphId.chat(s.chat) else null }

        fun notDevice(friend: PublicKey) = friend != account && !isDevice(friend) && friend != pk

        val c = e.content
        return when (e.graph) {
            graph -> {
                when (c) {
                    is Content.ReadUpTo, is Content.MergeChat, is Content.RelayBot -> true
                    is Content.SettingContent, is Content.ClearSetting -> true
                    is Content.WantFriend -> notDevice(c.pk)
                    is Content.UnwantFriend -> notDevice(c.pk)
                    is Content.AnswerInvite, is Content.InviteToChat -> true
                    is Content.Wish -> isWishable(c.subject, c.value)
                    is Content.Device -> true
                    is Content.DeviceInfo -> c.device == pk
                    is Content.PushEndpoint -> c.device == pk
                    is Content.DeviceGone -> c.pk != account
                    is Content.NewChat, is Content.JoinChat -> true
                    else -> false
                }
            }

            in friendChats -> {
                c is Content.Send || c is Content.FileAnswered || (c is Content.File && !c.incoming && c.blob != null)
            }

            in chats, in wereIn -> {
                c is Content.Send || c is Content.SendPrivately || (c is Content.File && !c.incoming && c.blob != null)
            }

            else -> {
                false
            }
        }
    }

    /** Tell the devices in session what's true now, if it changed. */
    fun setLive(facts: List<Pair<Subject, Value>>) {
        val now = Facts().apply { update(facts) }
        if (now == live) return
        live = now
        for (pk in inSession) send(pk, Session.factBatches(live.all(), true))
    }

    fun wantBlob(
        pk: PublicKey,
        blob: BlobId,
    ) = send(pk, listOf(SessionMessage.WantBlob(blob)))

    fun noBlob(
        pk: PublicKey,
        blob: BlobId,
    ) = send(pk, listOf(SessionMessage.NoBlob(blob)))

    private companion object {
        const val PAIRING_CODE_SIZE = 16

        /** A pairing code works for 10 minutes. */
        const val PAIRING_MS = 10 * 60 * 1000L
    }
}
