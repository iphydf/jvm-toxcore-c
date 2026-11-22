package chat.tox.sync

import java.util.TreeMap
import java.util.TreeSet

/**
 * Store device events and graph heads. We forward events byte for byte. Every
 * device computes the same event IDs.
 */
class EventStore {
    private class Stored(
        val event: Event,
        val bytes: Bytes,
    )

    private val events = TreeMap<EventId, Stored>()

    /** The events of each graph, last added first. */
    private val graphs = TreeMap<GraphId, ArrayDeque<EventId>>()
    private val heads = TreeMap<GraphId, List<EventId>>()

    /** The parents of the events in each graph. */
    private val referenced = TreeMap<GraphId, TreeSet<EventId>>()

    /** The events waiting for each parent we don't have yet. */
    private val waiting = TreeMap<EventId, TreeSet<EventId>>()

    /**
     * The events with a parent that we don't have yet, per graph. [frontier]
     * returns these.
     */
    private val gaps = TreeMap<GraphId, TreeSet<EventId>>()

    /** The lowest rank per graph. */
    private val lowest = TreeMap<GraphId, ULong>()

    /** The total size of the encoded events. */
    var byteCount: Int = 0
        private set

    /** Add an event from its bytes. If the store has it already, this does nothing. */
    fun insert(bytes: Bytes): Result<EventId> {
        if (bytes.size > MAX_EVENT) return Result.failure(DecodeError("Event too long"))
        val i = EventId.of(bytes)
        if (member(i)) return Result.success(i)
        val event = Event.decode(bytes).getOrElse { return Result.failure(it) }
        if (!rankFits(event, event.parents.mapNotNull { lookup(it)?.rank })) {
            return Result.failure(DecodeError("Rank doesn't follow its parents'"))
        }
        add(i, event, bytes)
        return Result.success(i)
    }

    /** Create a new event after all current [graph] heads. */
    fun create(
        graph: GraphId,
        author: PublicKey,
        time: Long,
        content: Content,
    ): Pair<EventId, Bytes> {
        val parents = headsOf(graph).toSortedSet().toList()
        val rank = parents.mapNotNull { lookup(it)?.rank }.maxOrNull()?.plus(1u) ?: 0u
        val event = Event(graph, author, parents, rank, time, content)
        val bytes = event.encode()
        val i = EventId.of(bytes)
        add(i, event, bytes)
        return i to bytes
    }

    private fun add(
        i: EventId,
        event: Event,
        bytes: Bytes,
    ) {
        val graph = event.graph
        val refs = referenced[graph] ?: TreeSet()
        val absent = event.parents.filter { !member(it) }
        // The events for which this was the last missing parent.
        val complete =
            waiting[i].orEmpty().filter { c ->
                lookup(c)?.parents.orEmpty().all { p -> p == i || member(p) }
            }
        val graphOf = complete.associateWith { c -> lookup(c)?.graph ?: graph }
        val kept = headsOf(graph).filter { it !in event.parents }
        val newHeads = if (i in refs) kept else kept + i
        val newBytes = if (member(i)) 0 else bytes.size

        events[i] = Stored(event, bytes)
        graphs.getOrPut(graph) { ArrayDeque() }.addFirst(i)
        heads[graph] = newHeads
        referenced[graph] = TreeSet(refs).apply { addAll(event.parents) }
        waiting.remove(i)
        for (p in absent) waiting.getOrPut(p) { TreeSet() }.add(i)
        for (c in complete) gaps[graphOf.getValue(c)]?.remove(c)
        if (absent.isNotEmpty()) gaps.getOrPut(graph) { TreeSet() }.add(i)
        lowest.merge(graph, event.rank) { a, b -> minOf(a, b) }
        byteCount += newBytes
    }

    fun lookup(i: EventId): Event? = events[i]?.event

    fun member(i: EventId): Boolean = events.containsKey(i)

    fun bytesOf(i: EventId): Bytes? = events[i]?.bytes

    val ids: Set<EventId> get() = events.keys

    val count: Int get() = events.size

    val graphIds: List<GraphId> get() = graphs.keys.toList()

    fun headsOf(g: GraphId): List<EventId> = heads[g].orEmpty()

    fun allHeads(): List<Pair<GraphId, List<EventId>>> = heads.map { it.key to it.value }

    fun countIn(g: GraphId): Int = idsIn(g).size

    /** Get the events of a graph, last added first. */
    fun idsIn(g: GraphId): List<EventId> = graphs[g]?.toList().orEmpty()

    private fun eventsIn(g: GraphId): List<Pair<EventId, Event>> = idsIn(g).map { it to events.getValue(it).event }

    fun missing(g: GraphId): Set<EventId> = frontier(g).flatMap { (_, e) -> e.parents.filter { !member(it) } }.toSortedSet()

    /** Return [g] events with missing parents. */
    fun frontier(g: GraphId): List<Pair<EventId, Event>> = gaps[g].orEmpty().mapNotNull { i -> lookup(i)?.let { i to it } }

    fun lowestRank(g: GraphId): ULong? = lowest[g]

    /** Get up to [limit] ancestors of the [start] events, newest (highest rank) first. */
    fun ancestors(
        start: List<EventId>,
        limit: Int,
    ): List<EventId> =
        walk(
            start.flatMap { lookup(it)?.parents.orEmpty() },
            limit,
            { lookup(it)?.rank },
            { lookup(it)?.parents.orEmpty() },
        )

    /** Sort [g] events by rank and ID. Last-writer-wins applies events in this order. */
    fun byRank(g: GraphId): List<Pair<EventId, Event>> = eventsIn(g).sortedWith(compareBy({ it.second.rank }, { it.first }))

    /**
     * Get the events by rank, effective time, then ID. The effective time of an
     * event is never before that of its parents, so a fast clock can't move an
     * event back in history.
     */
    fun displayOrder(g: GraphId): List<Pair<EventId, Event>> {
        val ranked = byRank(g)
        val effective = HashMap<EventId, Long>()
        for ((i, e) in ranked) effective[i] = (listOf(e.time) + e.parents.mapNotNull { effective[it] }).max()
        return ranked.sortedWith(compareBy({ it.second.rank }, { effective.getValue(it.first) }, { it.first }))
    }

    companion object {
        const val MAX_EVENT: Int = 64 * 1024

        /**
         * Every rank must stay below this limit. Adding 1 always fits in a double.
         */
        val MAX_RANK: ULong = 1uL shl 53

        /**
         * Return true if the rank is 1 more than the highest rank of the
         * parents. We can only check the [known] ranks of parents. The others
         * may come later, as history pages arrive newest first.
         */
        internal fun rankFits(
            event: Event,
            known: List<ULong>,
        ): Boolean =
            event.rank < MAX_RANK &&
                when {
                    known.isEmpty() -> true
                    known.size == event.parents.size -> event.rank == known.max() + 1u
                    else -> event.rank > known.max()
                }

        /**
         * Walk back from [start] through the parents, taking up to [limit]
         * events, each once. We take the highest rank (then ID) first, and skip
         * events with no known rank.
         */
        internal fun walk(
            start: List<EventId>,
            limit: Int,
            rankOf: (EventId) -> ULong?,
            parentsOf: (EventId) -> List<EventId>,
        ): List<EventId> {
            val queue = TreeSet(compareBy<Pair<ULong, EventId>>({ it.first }, { it.second }))
            val seen = HashSet<EventId>()

            fun push(i: EventId) {
                val r = rankOf(i) ?: return
                if (seen.add(i)) queue.add(r to i)
            }
            start.forEach(::push)
            val found = mutableListOf<EventId>()
            while (found.size < limit) {
                val (_, i) = queue.pollLast() ?: break
                parentsOf(i).forEach(::push)
                found.add(i)
            }
            return found
        }
    }
}
