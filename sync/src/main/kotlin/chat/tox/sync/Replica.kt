package chat.tox.sync

/**
 * A copy of an account on a device. The home device runs the account on Tox.
 *
 * [index] indexes the events in storage. Apps keep the events in storage and
 * read them from there. Only a replica made from a store (in tests) has [kept],
 * which holds all events.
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

    /** Feature bitmask from the last home `Hello` or 0 initially. */
    var features: ULong = 0u
        private set

    /** We asked for the latest page of these conversations in this session. */
    private val paged = HashSet<GraphId>()

    /**
     * We map graphs with pending home replies to the sentinel event.
     */
    private val asking = HashMap<GraphId, EventId>()

    /** We asked for the ancestors of these events in this session. */
    private val below = HashSet<EventId>()

    /** We requested these parent events by ID in this session. */
    private val wanted = HashSet<EventId>()

    /** Graph digests from the `Summary` we sent in this session. */
    private val sent = HashMap<GraphId, HeadsDigest>()

    /** Graphs with a different digest in the home's `Summary` (null before one arrives). */
    private var behindGraphs: HashSet<GraphId>? = null

    /** Heads reported by the home that we don't have yet. */
    private val behindHeads = HashSet<EventId>()

    val live = Facts()

    /** Monotonic read-up-to marks per graph, preserved across reconnects. */
    val readMarks = HashMap<GraphId, Pair<ULong, EventId>>()

    /** Advance the read mark for [mark.graph] and send it live if in a session. */
    fun markRead(mark: ReadMark): List<SessionMessage> {
        val advanced = Session.mergeRead(listOf(mark), readMarks)
        return if (inSession && advanced.isNotEmpty()) Session.readBatches(advanced) else emptyList()
    }

    /**
     * True once we have caught up with the home's `Summary` and have no
     * pending requests. False outside a session or before the first `Summary`.
     */
    val caughtUp: Boolean
        get() = inSession && asking.isEmpty() && behindGraphs?.isEmpty() == true && behindHeads.isEmpty()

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
        sent.clear()
        behindGraphs = null
        behindHeads.clear()
    }

    /**
     * Create an event by us, and get the messages to send the home for it.
     * Outside a session, we send nothing, as the summaries in the next session
     * catch up.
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
                    // Ask again about old gaps, e.g. if we stopped in the middle
                    // of catching up. If we already have the home's heads, nothing
                    // else in the session would make us ask.
                    val heads = index.allHeads()
                    for ((g, hs) in heads) sent[g] = HeadsDigest.of(hs)
                    val summary = Session.summaryOf(heads)
                    val reads =
                        Session.readBatches(
                            readMarks.entries
                                .sortedBy { it.key.bytes }
                                .map { (g, v) -> ReadMark(g, v.first, v.second) },
                        )
                    listOf(summary) + reads + index.graphs.flatMap { forGraph(it, false) }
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

            message is SessionMessage.Read -> {
                Session.mergeRead(message.marks, readMarks)
                emptyList()
            }

            message is SessionMessage.Summary -> {
                val differing = HashSet<GraphId>()
                for ((g, d) in message.graphs) {
                    if (sent[g] != d) differing.add(g)
                }
                behindGraphs = differing
                behindHeads.clear()
                Session.headsAnswer(index.allHeads(), index::member, message)
            }

            message is SessionMessage.Heads -> {
                behindGraphs?.remove(message.graph)
                if (behindGraphs != null) {
                    for (h in message.heads) {
                        if (!index.member(h)) behindHeads.add(h)
                    }
                }
                Session.headsAnswer(index.allHeads(), index::member, message)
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
     * Ask for the page before the oldest events that we have of a conversation.
     * The answer comes as `Events`. We ask nothing outside a session, once we
     * have all of it, or while the home is still answering us about the
     * conversation. We also ask nothing if the last page brought no older
     * events.
     */
    fun older(g: GraphId): List<SessionMessage> {
        val ids = index.frontier(g).map { it.first }
        return if (inSession && g !in asking && ids.any { it !in below }) history(g, ids, HISTORY_PAGE) else emptyList()
    }

    /** Ask for the ancestors of [ids]. */
    private fun history(
        g: GraphId,
        ids: List<EventId>,
        limit: Long,
    ): List<SessionMessage> {
        below.addAll(ids)
        return asking(g, ids, listOf(SessionMessage.History(g, ids, limit.toULong())))
    }

    /**
     * Query the home for [ids] in graph [g]. The home will reply in request
     * order. We already store the newest event in [ids] and request that event
     * last with `Want`. We know prior replies finished when that event arrives.
     * Until then we pause queries for [g], because pending replies may fill
     * gaps.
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
        // Record graph IDs for both new and duplicate incoming events.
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
        behindHeads.removeAll { index.member(it) }
        // Each graph once. The graph of the newest event goes first.
        // Send Heads to confirm received events so the home won't push them.
        return came.asReversed().distinct().flatMap { g ->
            listOf(SessionMessage.Heads(g, index.headsOf(g))) + forGraph(g, g in grew)
        }
    }

    /**
     * Get the next requests for a graph after events came for it.
     *
     * If we have none of the parents of an event, we ask for a `History` from
     * it, once. If we have some of the parents, a `History` would walk through
     * those again. For such events, we ask for the missing parents by ID
     * instead (once each). We also ask by ID for parents that a `History`
     * didn't bring.
     */
    private fun forGraph(
        g: GraphId,
        grown: Boolean,
    ): List<SessionMessage> {
        if (g in asking) return emptyList()
        val ids = gap(g)
        if (ids == null) {
            if (grown && g != account && g !in sent && index.frontier(g).isNotEmpty() && g !in paged) {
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
        if (parents.isEmpty()) {
            val newRanks = new.mapNotNull { index.rankOf(it) }
            val minNew = newRanks.minOrNull()
            val maxNew = newRanks.maxOrNull()
            val maxBelow =
                if (minNew != null) {
                    index
                        .headsOf(g)
                        .mapNotNull { index.rankOf(it) }
                        .filter { it < minNew }
                        .maxOrNull()
                } else {
                    null
                }
            val limit =
                if (maxNew != null && maxBelow != null && maxNew > maxBelow + 1u) {
                    minOf(Session.MAX_HISTORY, (maxNew - maxBelow - 1u).toLong())
                } else {
                    Session.MAX_HISTORY
                }
            return history(g, new, limit)
        }
        wanted.addAll(parents)
        return asking(g, byId, Session.want(parents))
    }

    /**
     * Return gap events in [g] or null if none exist. For conversation graphs
     * we skip events at the lowest stored rank. We fetch conversation history
     * in pages via [older].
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
         * The number of events in a page of history. We start a conversation
         * from its latest page, and ask for older pages when needed.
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
