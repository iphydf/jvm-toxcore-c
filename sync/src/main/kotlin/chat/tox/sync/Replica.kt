package chat.tox.sync

/**
 * A copy of an account on a device whose home runs it on Tox.
 *
 * Takes our key, the home key, and the [index] of the events in storage.
 * [kept] holds all events, but only in a replica made from a store, which
 * tests do. Apps keep the events in storage and read them from there.
 */
class Replica(
    val device: PublicKey,
    home: PublicKey,
    val index: Index,
    val kept: EventStore? = null,
) {
    val account: GraphId = GraphId.account(home)

    var inSession: Boolean = false
        private set

    /** The features of the last `Hello` from the home, or 0 before one came. */
    var features: ULong = 0u
        private set

    /** Conversations we asked for the latest page of in this session. */
    private val paged = HashSet<GraphId>()

    /**
     * The graphs that the home is still answering us about, and the event that
     * ends each answer.
     */
    private val asking = HashMap<GraphId, EventId>()

    /** Events we asked the ancestors of in this session. */
    private val below = HashSet<EventId>()

    /** The parents we asked for by ID in this session. */
    private val wanted = HashSet<EventId>()

    val live = Facts()

    fun offline() {
        forget()
        inSession = false
    }

    /** Forget what we asked the home. A new session starts with this. */
    private fun forget() {
        paged.clear()
        asking.clear()
        below.clear()
        wanted.clear()
    }

    /**
     * A new event by us, and what to send the home for it. Nothing outside a
     * session (the next one's summaries catch up).
     */
    fun author(
        g: GraphId,
        time: Long,
        content: Content,
    ): Triple<EventId, Bytes, List<SessionMessage>> {
        val (i, bytes) = index.create(g, device, time, content)
        kept?.insert(bytes)
        return Triple(i, bytes, if (inSession) listOf(SessionMessage.Events(listOf(bytes))) else emptyList())
    }

    fun received(message: SessionMessage): List<SessionMessage> =
        when {
            message is SessionMessage.Hello -> {
                forget()
                features = message.features
                inSession = SessionMessage.syncsAccounts(message.features)
                if (inSession) {
                    // Ask again about the gaps from before, for example after we
                    // stopped in the middle of catching up. We may hold the home's
                    // heads already, and then nothing else in the session would
                    // make us ask.
                    val summary = Session.summaryOf(index.allHeads())
                    listOf(summary) + index.graphs.flatMap { forGraph(it, false) }
                } else {
                    emptyList()
                }
            }

            !inSession -> {
                emptyList()
            }

            message is SessionMessage.Events -> {
                addEvents(message.events)
            }

            message is SessionMessage.Facts -> {
                if (message.all) live.clear()
                live.update(message.facts)
                emptyList()
            }

            else -> {
                val read = Session.reading(message)
                when {
                    read != null -> kept?.let { Session.answerRead(it, read) }.orEmpty()
                    else -> Session.headsAnswer(index.allHeads(), index::member, message)
                }
            }
        }

    /**
     * Asks for the page before the oldest events we have of a conversation. Its
     * answer comes as `Events`. Nothing outside a session, once we have it
     * all, or while the home is still answering us about the conversation.
     * Also nothing if the last page we asked for brought no older events.
     */
    fun older(g: GraphId): List<SessionMessage> {
        val ids = index.frontier(g).map { it.first }
        return if (inSession && g !in asking && ids.any { it !in below }) history(g, ids, HISTORY_PAGE) else emptyList()
    }

    /** Ask for the ancestors of these events. */
    private fun history(
        g: GraphId,
        ids: List<EventId>,
        limit: Long,
    ): List<SessionMessage> {
        below.addAll(ids)
        return asking(g, ids, listOf(SessionMessage.History(g, ids, limit.toULong())))
    }

    /**
     * Ask the home about these events of a graph. The home answers in the order
     * we ask. So we ask for the newest of the events last, which we have: when
     * it comes, the answers before it are complete. Until then we ask nothing
     * else about the graph, because an answer may still bring it.
     */
    private fun asking(
        g: GraphId,
        ids: List<EventId>,
        messages: List<SessionMessage>,
    ): List<SessionMessage> {
        val end =
            ids
                .mapNotNull { i -> index.rankOf(i)?.let { it to i } }
                .maxWithOrNull(compareBy({ it.first }, { it.second }))
                ?.second ?: return emptyList()
        asking[g] = end
        return messages + SessionMessage.Want(listOf(end))
    }

    private fun addEvents(events: List<Bytes>): List<SessionMessage> {
        // Graphs of what came, also for events we had already.
        val came = mutableListOf<GraphId>()
        val grew = HashSet<GraphId>()
        for (bytes in events) {
            val held = index.graphOf(EventId.of(bytes))
            if (held != null) {
                came.add(held)
                continue
            }
            val event = index.insert(bytes).getOrNull()?.second ?: continue
            came.add(event.graph)
            grew.add(event.graph)
        }
        kept?.let { store -> events.forEach { store.insert(it) } }
        val ended = events.mapTo(HashSet()) { EventId.of(it) }
        asking.values.removeAll { it in ended }
        // Each graph once. The graph of the newest event goes first.
        return came.asReversed().distinct().flatMap { forGraph(it, it in grew) }
    }

    /**
     * Get the next requests for a graph that events came for.
     *
     * An event with none of its parents starts a `History`, once. The home
     * walks back from the parents, and we have none of them. From an event
     * with some of its parents it would walk through the ones we have again.
     * So we ask for the missing parents of those by ID first, once, and for
     * the parents that a `History` didn't bring.
     */
    private fun forGraph(
        g: GraphId,
        grown: Boolean,
    ): List<SessionMessage> {
        if (g in asking) return emptyList()
        val ids = gap(g)
        if (ids == null) {
            if (grown && g != account && g !in paged) {
                paged.add(g)
                return history(g, index.headsOf(g), HISTORY_PAGE)
            }
            return emptyList()
        }
        val (new, rest) = ids.partition { index.bare(it) && it !in below }
        val byId = rest.filter { i -> index.lacking(i).any { it !in wanted } }
        val parents =
            byId
                .flatMap { index.lacking(it) }
                .filter { it !in wanted }
                .toSortedSet()
                .toList()
        if (parents.isEmpty()) return history(g, new, Session.MAX_HISTORY)
        wanted.addAll(parents)
        return asking(g, byId, Session.want(parents))
    }

    /**
     * Events whose ancestors we ask for while a graph has a gap: all of the
     * account's, and in conversations those above the oldest event we have.
     */
    private fun gap(g: GraphId): List<EventId>? {
        val oldest = if (g == account) null else index.lowestRank(g)
        return index
            .frontier(g)
            .filter { (_, rank) -> oldest == null || rank > oldest }
            .map { it.first }
            .ifEmpty { null }
    }

    companion object {
        /**
         * We start conversations from their latest events, and ask for older
         * ones when wanted.
         */
        const val HISTORY_PAGE: Long = 50

        /** Make a replica that keeps all events in memory. Tests use this. */
        fun of(
            device: PublicKey,
            home: PublicKey,
            store: EventStore,
        ): Replica = Replica(device, home, Index.of(store), store)
    }
}
