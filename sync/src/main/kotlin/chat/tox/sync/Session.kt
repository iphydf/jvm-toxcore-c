package chat.tox.sync

/**
 * The sync session. Both ends send a [SessionMessage.Summary] and answer the
 * other's summary with [SessionMessage.Heads] for the graphs that differ. Each
 * end asks for missing heads with [SessionMessage.Want], and answers `Want` and
 * [SessionMessage.History] from its own store.
 */
object Session {
    /** This keeps replies small. Live events shouldn't wait behind a big reply. */
    private const val MAX_EVENTS_BYTES = 64 * 1024

    private const val MAX_WANT = 64

    /** Max events in a [SessionMessage.History] answer. */
    const val MAX_HISTORY: Long = 500

    fun summary(store: EventStore): SessionMessage = summaryOf(store.allHeads())

    /** Make our summary from the heads of each graph. */
    fun summaryOf(heads: List<Pair<GraphId, List<EventId>>>): SessionMessage =
        SessionMessage.Summary(heads.map { (g, hs) -> g to HeadsDigest.of(hs) })

    /**
     * Get our heads for the graphs that the other side has with different heads,
     * or doesn't have. The other side answers our summary with the heads of the
     * graphs that only it has.
     */
    fun headsFor(
        heads: List<Pair<GraphId, List<EventId>>>,
        theirs: List<Pair<GraphId, HeadsDigest>>,
    ): List<SessionMessage> {
        val digests = theirs.toMap()
        return heads.filter { (g, hs) -> digests[g] != HeadsDigest.of(hs) }.map { (g, hs) -> SessionMessage.Heads(g, hs) }
    }

    /**
     * Answer a [SessionMessage.Summary] or [SessionMessage.Heads] from our
     * heads and the events we [have]. We answer `Want` and `History` with a
     * [Reading].
     */
    fun headsAnswer(
        heads: List<Pair<GraphId, List<EventId>>>,
        have: (EventId) -> Boolean,
        message: SessionMessage,
    ): List<SessionMessage> =
        when (message) {
            is SessionMessage.Summary -> headsFor(heads, message.graphs)
            is SessionMessage.Heads -> want(message.heads.filter { !have(it) })
            else -> emptyList()
        }

    fun want(ids: List<EventId>): List<SessionMessage> = ids.chunked(MAX_WANT).map(SessionMessage::Want)

    /** Split events into [SessionMessage.Events] messages of at most [MAX_EVENTS_BYTES]. A bigger event goes alone. */
    fun batches(events: List<Bytes>): List<SessionMessage> {
        val out = mutableListOf<SessionMessage>()
        var batch = mutableListOf<Bytes>()
        var size = 0
        for (e in events) {
            if (size + e.size > MAX_EVENTS_BYTES && batch.isNotEmpty()) {
                out.add(SessionMessage.Events(batch))
                batch = mutableListOf()
                size = 0
            }
            batch.add(e)
            size += e.size
        }
        if (batch.isNotEmpty()) out.add(SessionMessage.Events(batch))
        return out
    }

    /**
     * Split live facts into [SessionMessage.Facts] messages of at most
     * [MAX_EVENTS_BYTES]. When [all] is true, the first message carries
     * `all = true` (even if empty) and subsequent chunks carry `all = false`.
     */
    fun factBatches(
        facts: List<Pair<Subject, Value>>,
        all: Boolean,
    ): List<SessionMessage> {
        if (facts.isEmpty()) return if (all) listOf(SessionMessage.Facts(emptyList(), true)) else emptyList()
        val out = mutableListOf<SessionMessage>()
        var batch = mutableListOf<Pair<Subject, Value>>()
        var size = 0
        var isAll = all
        for (fact in facts) {
            val len = SessionMessage.Facts(listOf(fact), false).encode().size
            if (size + len > MAX_EVENTS_BYTES && batch.isNotEmpty()) {
                out.add(SessionMessage.Facts(batch, isAll))
                batch = mutableListOf()
                size = 0
                isAll = false
            }
            batch.add(fact)
            size += len
        }
        if (batch.isNotEmpty()) out.add(SessionMessage.Facts(batch, isAll))
        return out
    }

    /** Split read marks into [SessionMessage.Read] messages of at most [MAX_EVENTS_BYTES]. */
    fun readBatches(marks: List<ReadMark>): List<SessionMessage> {
        if (marks.isEmpty()) return emptyList()
        val out = mutableListOf<SessionMessage>()
        var batch = mutableListOf<ReadMark>()
        var size = 0
        for (mark in marks) {
            val len = SessionMessage.Read(listOf(mark)).encode().size
            if (size + len > MAX_EVENTS_BYTES && batch.isNotEmpty()) {
                out.add(SessionMessage.Read(batch))
                batch = mutableListOf()
                size = 0
            }
            batch.add(mark)
            size += len
        }
        if (batch.isNotEmpty()) out.add(SessionMessage.Read(batch))
        return out
    }

    /** Merge incoming read marks monotonically by `max (rank, event)` per graph. */
    fun mergeRead(
        incoming: List<ReadMark>,
        current: MutableMap<GraphId, Pair<ULong, EventId>>,
    ): List<ReadMark> {
        val advanced = mutableListOf<ReadMark>()
        for (mark in incoming) {
            val cur = current[mark.graph]
            val newer =
                cur == null ||
                    mark.rank > cur.first ||
                    (mark.rank == cur.first && mark.event > cur.second)
            if (newer) {
                current[mark.graph] = mark.rank to mark.event
                advanced.add(mark)
            }
        }
        return advanced
    }

    /**
     * Get the replies that only need the store. The caller handles
     * [SessionMessage.Events] and [SessionMessage.Facts], as it knows what to
     * accept.
     */
    fun answer(
        store: EventStore,
        message: SessionMessage,
    ): List<SessionMessage> =
        when (message) {
            is SessionMessage.Summary -> {
                headsFor(store.allHeads(), message.graphs)
            }

            is SessionMessage.Heads -> {
                want(message.heads.filter { !store.member(it) })
            }

            is SessionMessage.Want -> {
                batches(message.ids.take(MAX_WANT).mapNotNull(store::bytesOf))
            }

            is SessionMessage.History -> {
                batches(
                    store
                        .ancestors(message.before, minOf(message.limit, MAX_HISTORY.toULong()).toInt())
                        .filter { store.lookup(it)?.graph == message.graph }
                        .mapNotNull(store::bytesOf),
                )
            }

            else -> {
                emptyList()
            }
        }

    /** Requests that need the stored event bytes to answer. */
    sealed class Reading {
        /** For a `Want`, with at most [MAX_WANT] IDs. */
        data class Events(
            val ids: List<EventId>,
        ) : Reading()

        /** Read request for a `History` capped at [MAX_HISTORY]. */
        data class History(
            val graph: GraphId,
            val before: List<EventId>,
            val limit: Int,
        ) : Reading()
    }

    fun reading(message: SessionMessage): Reading? =
        when (message) {
            is SessionMessage.Want -> {
                Reading.Events(message.ids.take(MAX_WANT))
            }

            is SessionMessage.History -> {
                Reading.History(message.graph, message.before, minOf(message.limit, MAX_HISTORY.toULong()).toInt())
            }

            else -> {
                null
            }
        }

    /** Answer a read from the store with [answer]. */
    fun answerRead(
        store: EventStore,
        read: Reading,
    ): List<SessionMessage> =
        when (read) {
            is Reading.Events -> answer(store, SessionMessage.Want(read.ids))
            is Reading.History -> answer(store, SessionMessage.History(read.graph, read.before, read.limit.toULong()))
        }

    /** Answer a `Want` using matching bytes in requested order. */
    fun eventsAnswer(
        ids: List<EventId>,
        found: Map<EventId, Bytes>,
    ): List<SessionMessage> = batches(ids.mapNotNull(found::get))

    /** Event returned by a history read. [parents] lists available parent IDs and ranks. */
    data class Walked(
        val rank: ULong,
        val graph: GraphId,
        val bytes: Bytes,
        val parents: List<Pair<EventId, ULong>>,
    )

    /**
     * Answer a `History` from the events that a read found: the asked events and
     * the ancestors that [EventStore.ancestors] takes. The read doesn't keep the
     * order. We walk the events again here to get the same order.
     */
    fun historyAnswer(
        graph: GraphId,
        before: List<EventId>,
        limit: Int,
        found: Map<EventId, Walked>,
    ): List<SessionMessage> {
        val ranks = found.values.flatMap { it.parents }.toMap()
        val taken =
            EventStore.walk(
                before.flatMap { found[it]?.parents.orEmpty().map { (p, _) -> p } },
                limit,
                ranks::get,
                { i -> found[i]?.parents.orEmpty().map { it.first } },
            )
        return batches(taken.mapNotNull { found[it] }.filter { it.graph == graph }.map { it.bytes })
    }
}
