package chat.tox.sync

import java.util.TreeMap
import java.util.TreeSet

/**
 * Index of events without their contents: graphs and ranks of events, heads
 * and gaps of graphs. The caller keeps the events.
 */
class Index {
    private class Indexed(
        /** The graph of the event. */
        val graph: GraphId,
        val rank: ULong,
    )

    /** An event at a gap. We keep its number of parents and the parents we lack. */
    private class Gap(
        val parents: Int,
        val missing: TreeSet<EventId>,
    )

    private val indexed = HashMap<EventId, Indexed>()
    private val heads = TreeMap<GraphId, List<EventId>>()

    /** The events waiting for each missing parent. */
    private val waiting = HashMap<EventId, TreeSet<EventId>>()

    /** The events at a gap, per graph. This is the [frontier]. */
    private val gaps = HashMap<GraphId, TreeMap<EventId, Gap>>()
    private val lowest = HashMap<GraphId, ULong>()

    var count: Int = 0
        private set

    /** The size of all the events as they came. */
    var byteCount: Int = 0
        private set

    /** The events taken or made since [withoutAdded], in that order. */
    private val recent = mutableListOf<Triple<EventId, Event, Bytes>>()

    /**
     * Add an event from its bytes, unless it's there already. The caller gets
     * the decoded event to keep, or null if the index had it.
     */
    fun insert(bytes: Bytes): Result<Pair<EventId, Event?>> {
        if (bytes.size > EventStore.MAX_EVENT) return Result.failure(DecodeError("Event too long"))
        val i = EventId.of(bytes)
        if (member(i)) return Result.success(i to null)
        val event = Event.decode(bytes).getOrElse { return Result.failure(it) }
        if (!EventStore.rankFits(event, event.parents.mapNotNull { rankOf(it) })) {
            return Result.failure(DecodeError("Rank doesn't follow its parents'"))
        }
        add(i, event, bytes.size)
        recent.add(Triple(i, event, bytes))
        return Result.success(i to event)
    }

    /** Create a new event after every head of its graph. */
    fun create(
        graph: GraphId,
        author: PublicKey,
        time: Long,
        content: Content,
    ): Pair<EventId, Bytes> {
        val parents = headsOf(graph).toSortedSet().toList()
        val rank = parents.mapNotNull { rankOf(it) }.maxOrNull()?.plus(1u) ?: 0u
        val event = Event(graph, author, parents, rank, time, content)
        val bytes = event.encode()
        val i = EventId.of(bytes)
        add(i, event, bytes.size)
        recent.add(Triple(i, event, bytes))
        return i to bytes
    }

    /** The events taken or made since [withoutAdded], in that order. */
    fun added(): List<Triple<EventId, Event, Bytes>> = recent.toList()

    fun withoutAdded() = recent.clear()

    /**
     * Add an event, given its ID and the length of the bytes. The caller checks
     * that the index doesn't have it yet.
     */
    fun add(
        i: EventId,
        event: Event,
        size: Int,
    ) = add(i, event.graph, event.rank, event.parents, size)

    /**
     * Add a stored event, from its ID, graph, rank, parents and size. Stored
     * events can come in any order.
     */
    fun add(
        i: EventId,
        graph: GraphId,
        rank: ULong,
        parents: List<EventId>,
        size: Int,
    ) {
        val absent = parents.filter { it !in indexed }
        val children = waiting[i].orEmpty().toList()
        // Some event of this graph came first and listed this one as a parent.
        // So this one isn't a head.
        val referenced = children.any { indexed[it]?.graph == graph }
        val kept = headsOf(graph).filter { it !in parents }

        indexed[i] = Indexed(graph, rank)
        heads[graph] = if (referenced) kept else kept + i
        waiting.remove(i)
        for (p in absent) waiting.getOrPut(p) { TreeSet() }.add(i)
        // Remove this event from the missing parents of its children.
        for (c in children) {
            val childGraph = indexed[c]?.graph ?: continue
            val graphGaps = gaps[childGraph] ?: continue
            val gap = graphGaps[c] ?: continue
            gap.missing.remove(i)
            if (gap.missing.isEmpty()) graphGaps.remove(c)
            if (graphGaps.isEmpty()) gaps.remove(childGraph)
        }
        if (absent.isNotEmpty()) gaps.getOrPut(graph) { TreeMap() }[i] = Gap(parents.toSet().size, TreeSet(absent))
        lowest.merge(graph, rank) { a, b -> minOf(a, b) }
        count++
        byteCount += size
    }

    fun member(i: EventId): Boolean = indexed.containsKey(i)

    fun rankOf(i: EventId): ULong? = indexed[i]?.rank

    fun graphOf(i: EventId): GraphId? = indexed[i]?.graph

    val graphs: List<GraphId> get() = heads.keys.toList()

    fun headsOf(g: GraphId): List<EventId> = heads[g].orEmpty()

    fun allHeads(): List<Pair<GraphId, List<EventId>>> = heads.map { it.key to it.value }

    /**
     * Get the events with missing parents, and their ranks. Our history stops
     * or has a gap at these.
     */
    fun frontier(g: GraphId): List<Pair<EventId, ULong>> = gaps[g].orEmpty().keys.mapNotNull { i -> rankOf(i)?.let { i to it } }

    fun missing(g: GraphId): Set<EventId> = gaps[g].orEmpty().values.flatMapTo(TreeSet()) { it.missing }

    /** The parents we don't have of an event at a gap. */
    fun lacking(i: EventId): List<EventId> = gapOf(i)?.missing?.toList().orEmpty()

    /** Whether we have none of the parents of an event at a gap. */
    fun bare(i: EventId): Boolean = gapOf(i)?.let { it.missing.size == it.parents } ?: false

    private fun gapOf(i: EventId): Gap? = indexed[i]?.let { gaps[it.graph]?.get(i) }

    fun lowestRank(g: GraphId): ULong? = lowest[g]

    companion object {
        /** The index of a store's events. */
        fun of(store: EventStore): Index =
            Index().apply {
                for (g in store.graphIds) {
                    for ((i, e) in store.byRank(g)) add(i, e, store.bytesOf(i)?.size ?: 0)
                }
            }
    }
}
