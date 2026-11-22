package chat.tox.sync

import java.util.TreeMap
import java.util.TreeSet

/**
 * Event metadata index without payloads. This index tracks event graphs and
 * ranks. We also record graph heads and gaps. The caller stores full events.
 */
class Index {
    private class Indexed(
        val graph: GraphId,
        val rank: ULong,
    )

    /** An event at a gap. [parents] is the number of parents, and [missing] the ones we don't have. */
    private class Gap(
        val parents: Int,
        val missing: TreeSet<EventId>,
    )

    private val indexed = HashMap<EventId, Indexed>()
    private val heads = TreeMap<GraphId, List<EventId>>()

    /** The events waiting for each missing parent. */
    private val waiting = HashMap<EventId, TreeSet<EventId>>()

    /** The events at a gap, per graph. [frontier] returns these. */
    private val gaps = HashMap<GraphId, TreeMap<EventId, Gap>>()
    private val lowest = HashMap<GraphId, ULong>()

    var count: Int = 0
        private set

    /** The total size of the encoded events. */
    var byteCount: Int = 0
        private set

    /** The events inserted or created since the last [withoutAdded], in order. */
    private val recent = mutableListOf<Triple<EventId, Event, Bytes>>()

    /**
     * Add an event from its bytes. If the index already has it, return null.
     * Otherwise, return the decoded event for the caller to keep.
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

    /** Create a new event after all current graph heads. */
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

    /** Get the events inserted or created since the last [withoutAdded], in order. */
    fun added(): List<Triple<EventId, Event, Bytes>> = recent.toList()

    fun withoutAdded() = recent.clear()

    /**
     * Add an event. [size] is the length of its bytes. The caller must check
     * that the index doesn't have it yet.
     */
    fun add(
        i: EventId,
        event: Event,
        size: Int,
    ) = add(i, event.graph, event.rank, event.parents, size)

    /** Add a stored event. Stored events can come in any order. */
    fun add(
        i: EventId,
        graph: GraphId,
        rank: ULong,
        parents: List<EventId>,
        size: Int,
    ) {
        val absent = parents.filter { it !in indexed }
        val children = waiting[i].orEmpty().toList()
        // If an event of this graph came first and has this one as a parent,
        // this one isn't a head.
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
     * Return events with missing parents and rank values. History ends or
     * contains a gap here.
     */
    fun frontier(g: GraphId): List<Pair<EventId, ULong>> = gaps[g].orEmpty().keys.mapNotNull { i -> rankOf(i)?.let { i to it } }

    fun missing(g: GraphId): Set<EventId> = gaps[g].orEmpty().values.flatMapTo(TreeSet()) { it.missing }

    /** For an event at a gap, get the parents that we don't have. */
    fun lacking(i: EventId): List<EventId> = gapOf(i)?.missing?.toList().orEmpty()

    /** Return true if we have none of the parents of an event at a gap. */
    fun bare(i: EventId): Boolean = gapOf(i)?.let { it.missing.size == it.parents } ?: false

    private fun gapOf(i: EventId): Gap? = indexed[i]?.let { gaps[it.graph]?.get(i) }

    fun lowestRank(g: GraphId): ULong? = lowest[g]

    companion object {
        /** Build an index from stored events. */
        fun of(store: EventStore): Index =
            Index().apply {
                for (g in store.graphIds) {
                    for ((i, e) in store.byRank(g)) add(i, e, store.bytesOf(i)?.size ?: 0)
                }
            }
    }
}
