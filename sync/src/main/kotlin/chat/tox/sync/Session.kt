package chat.tox.sync

/**
 * What both ends of a session do: send a [SessionMessage.Summary], answer the
 * other's with [SessionMessage.Heads] where they're different, ask with
 * [SessionMessage.Want] for missing heads, and answer `Want` and
 * [SessionMessage.History] from their own store.
 */
object Session {
    /** Keeps replies small, so live events aren't stuck behind them. */
    private const val MAX_EVENTS_BYTES = 64 * 1024

    private const val MAX_WANT = 64

    /** Max events in a [SessionMessage.History] answer. */
    const val MAX_HISTORY: Long = 500

    fun summary(store: EventStore): SessionMessage = summaryOf(store.allHeads())

    /** Make our summary from the heads of each graph. */
    fun summaryOf(heads: List<Pair<GraphId, List<EventId>>>): SessionMessage =
        SessionMessage.Summary(heads.map { (g, hs) -> g to HeadsDigest.of(hs) })

    /**
     * Our heads of graphs the other side has differently or not at all. Graphs
     * only they have come back in their [SessionMessage.Heads] for our summary.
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
     * heads and the events we [have]. Reads answer `Want` and `History`.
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

    /** In as many [SessionMessage.Events] messages as they need. */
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
     * Replies that only need the store. [SessionMessage.Events] and
     * [SessionMessage.Facts] are for the caller, which knows what to accept.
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

    /** Requests that only the keeper of the event bytes can answer. */
    sealed class Reading {
        /** For a `Want`, at most [MAX_WANT] of them. */
        data class Events(
            val ids: List<EventId>,
        ) : Reading()

        /** For a `History`, with the limit at most [MAX_HISTORY]. */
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

    /** Answer a `Want` from the bytes found, in the order asked. */
    fun eventsAnswer(
        ids: List<EventId>,
        found: Map<EventId, Bytes>,
    ): List<SessionMessage> = batches(ids.mapNotNull(found::get))

    /** An event that a history read found, with the [parents] we have and their ranks. */
    data class Walked(
        val rank: ULong,
        val graph: GraphId,
        val bytes: Bytes,
        val parents: List<Pair<EventId, ULong>>,
    )

    /**
     * Answer a `History` from the events a read found: the asked ones and the
     * ancestors that [EventStore.ancestors] takes. We take those again here,
     * in the same order, as the read only says which.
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
