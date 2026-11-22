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
import chat.tox.sync.Scope
import chat.tox.sync.Session
import chat.tox.sync.SessionMessage
import chat.tox.sync.Subject
import chat.tox.sync.Value
import chat.tox.sync.isWishable

/**
 * The account of a profile with its Tox here, as the home of the other devices. Tox activity here becomes events for
 * the devices to sync, and device events come back for the client to carry out. The events are in [store], indexed in
 * [index]. [send] queues messages for a device on the Tox thread.
 */
internal class Home(
    val account: PublicKey,
    private val store: Store,
    private val send: (PublicKey, List<SessionMessage>) -> Unit,
) {
    val graph: GraphId = GraphId.account(account)
    val index: Index = store.eventIndex()

    /** The account, folded from its events, and the last event folded in, by rank and ID. */
    var state = AccountState()
        private set
    private var folded: Pair<ULong, EventId>? = null

    private class DeviceSession(
        val frames: Frame.Reassembler = Frame.Reassembler(),
        /** After the device's Hello. */
        var on: Boolean = false,
        /** Events of the device that wait for their parents. */
        val waiting: MutableList<Bytes> = mutableListOf(),
    )

    /** The devices online now. */
    private val sessions = HashMap<PublicKey, DeviceSession>()

    /** The code a new device may pair with, and until when. */
    private var pairing: Pair<String, Long>? = null

    /** The live facts, as the devices in session have them. */
    private var live = Facts()

    init {
        refold()
    }

    /** The devices of the account with names. The home is one of them after the first pairing. */
    val devices: Map<PublicKey, String> get() = state.devices

    fun isDevice(pk: PublicKey) = pk != account && pk in state.devices

    val inSession: List<PublicKey> get() = sessions.filterValues { it.on }.keys.toList()

    /** A new event by us, after every head of its graph, sent to the devices in session. */
    fun write(
        graph: GraphId,
        content: Content,
        time: Long = now(),
    ): EventId {
        val (i, _) = index.create(graph, account, time, content)
        taken()
        return i
    }

    /** Stores the events of the index that are new, applies them to the account, and pushes them to the devices. */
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

    /** A new pairing code, valid for [PAIRING_MS]. */
    fun newPairing(): String {
        val code = randomHex(PAIRING_CODE_SIZE).lowercase()
        pairing = code to now() + PAIRING_MS
        return code
    }

    /** Whether a friend request [message] carries our pairing code. It works once. */
    fun pairs(message: String): Boolean {
        val (code, until) = pairing ?: return false
        if (message != "pair:$code" || now() > until) return false
        pairing = null
        return true
    }

    /** Records [pk] as a device of the account, named [name]. */
    fun named(
        pk: PublicKey,
        name: String,
    ) {
        if (state.devices[pk] != name) write(graph, Content.Device(pk, name))
    }

    fun online(pk: PublicKey) {
        sessions[pk] = DeviceSession()
        send(pk, listOf(SessionMessage.homeHello))
    }

    fun offline(pk: PublicKey) {
        sessions.remove(pk)
    }

    /** A whole message from a device. */
    sealed class Taken {
        /** Events from the device that the home took, lowest rank first. */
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
    }

    /** Takes a packet from a device. Only devices have sessions: from anyone else we take nothing. */
    fun received(
        pk: PublicKey,
        packet: ByteArray,
    ): Taken? {
        val session = sessions[pk]?.takeIf { isDevice(pk) } ?: return null
        val bytes = session.frames.push(Bytes.of(packet)).getOrNull() ?: return null
        val message = SessionMessage.decode(bytes).getOrNull() ?: return null
        if (message is SessionMessage.Hello) {
            // A second Hello means that the device restarted before Tox noticed.
            val on = SessionMessage.syncsAccounts(message.features)
            send(pk, listOfNotNull(SessionMessage.homeHello.takeIf { on && session.on }))
            session.on = on
            if (on) send(pk, listOf(Session.summaryOf(index.allHeads()), SessionMessage.Facts(live.all(), true)))
            return null
        }
        if (!session.on) return null
        val read = Session.reading(message)
        return when {
            message is SessionMessage.Events -> take(pk, session, message.events)
            message is SessionMessage.WantBlob -> Taken.WantBlob(message.blob)
            message is SessionMessage.NoBlob -> Taken.NoBlob(message.blob)
            message is SessionMessage.Call -> Taken.Call(message)
            read != null -> null.also { send(pk, store.answer(read)) }
            else -> null.also { send(pk, Session.headsAnswer(index.allHeads(), index::member, message)) }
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
            // One taken event may complete the parents of another.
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
        val lacking = held.flatMap { it.second.parents }.filter { !index.member(it) }.distinct()
        send(pk, Session.want(lacking))
        return Taken.Events(took)
    }

    /** The kinds of events a device may write, and where. */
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
        // A device may send to a chat after we leave or get kicked. Such messages and files wait until we join the chat again.
        val wereIn = state.facts.all().mapNotNull { (s, v) -> if (s is Subject.Chat && v is Value.Joined) GraphId.chat(s.chat) else null }

        fun notDevice(friend: PublicKey) = friend != account && !isDevice(friend) && friend != pk

        fun ours(scope: Scope) =
            when (scope) {
                Scope.Account -> true
                is Scope.Conversation -> scope.graph in friendChats || scope.graph in chats
                is Scope.Unknown -> false
            }
        val c = e.content
        return when (e.graph) {
            graph -> {
                when (c) {
                    is Content.ReadUpTo, is Content.MergeChat, is Content.RelayBot -> true
                    is Content.SettingContent -> ours(c.scope)
                    is Content.ClearSetting -> ours(c.scope)
                    is Content.WantFriend -> notDevice(c.pk)
                    is Content.UnwantFriend -> notDevice(c.pk)
                    is Content.AnswerInvite -> state.invites[c.invite]?.isOpen == true
                    is Content.Wish -> isWishable(c.subject, c.value)
                    is Content.Device -> true
                    is Content.DeviceGone -> c.pk != account
                    is Content.NewChat, is Content.JoinChat -> true
                    is Content.InviteToChat -> c.chat in state.joinedChats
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

    /** Tells the devices in session what's true now, if it changed. */
    fun setLive(facts: List<Pair<Subject, Value>>) {
        val now = Facts().apply { update(facts) }
        if (now == live) return
        live = now
        for (pk in inSession) send(pk, listOf(SessionMessage.Facts(live.all(), true)))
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
