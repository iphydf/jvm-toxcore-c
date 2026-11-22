package chat.tox.sync

/** The SHA-256 of the sorted heads of a graph. Two devices with the same heads have the same digest. */
@JvmInline
value class HeadsDigest(
    val bytes: Bytes,
) {
    companion object {
        fun of(heads: List<EventId>): HeadsDigest = HeadsDigest(sha256(Bytes.concat(heads.sorted().map { it.bytes })))
    }
}

sealed class CallAction {
    /**
     * Answer or place the call, with or without video. The home calls this
     * device once it's connected.
     */
    data class Connect(
        val video: Boolean,
    ) : CallAction()

    /** End an active call or decline while ringing. */
    data object HangUp : CallAction()
}

/** A monotonic read marker for a single graph, merged by `max (rank, event)`. */
data class ReadMark(
    val graph: GraphId,
    val rank: ULong,
    val event: EventId,
)

/** Messages of a sync session. */
sealed class SessionMessage {
    data class Hello(
        val version: ULong,
        val features: ULong,
    ) : SessionMessage()

    data class Summary(
        val graphs: List<Pair<GraphId, HeadsDigest>>,
    ) : SessionMessage()

    data class Heads(
        val graph: GraphId,
        val heads: List<EventId>,
    ) : SessionMessage()

    data class Want(
        val ids: List<EventId>,
    ) : SessionMessage()

    /** Stored encoded event batch. */
    data class Events(
        val events: List<Bytes>,
    ) : SessionMessage()

    /** A request for at most [limit] ancestors of the [before] events, newest first. */
    data class History(
        val graph: GraphId,
        val before: List<EventId>,
        val limit: ULong,
    ) : SessionMessage()

    data class WantBlob(
        val blob: BlobId,
    ) : SessionMessage()

    data class NoBlob(
        val blob: BlobId,
    ) : SessionMessage()

    /** Live facts, which aren't stored. If [all] is set, this is all of them. */
    data class Facts(
        val facts: List<Pair<Subject, Value>>,
        val all: Boolean,
    ) : SessionMessage()

    /** Device call action targeting the call with [friend]. */
    data class Call(
        val friend: PublicKey,
        val action: CallAction,
    ) : SessionMessage()

    /** Monotonic read-up-to marks, merged by `max (rank, event)` per graph. */
    data class Read(
        val marks: List<ReadMark>,
    ) : SessionMessage()

    /** Serialise to `[tag, [fields]]` or `[tag, field]` when carrying a single field. */
    fun encode(): Bytes =
        when (this) {
            is Hello -> {
                tagged(0, MsgPack.array(MsgPack.uint(version), MsgPack.uint(features)))
            }

            is Summary -> {
                tagged(1, MsgPack.array(graphs.map { (g, d) -> MsgPack.array(MsgPack.bin(g.bytes), MsgPack.bin(d.bytes)) }))
            }

            is Heads -> {
                tagged(2, MsgPack.array(MsgPack.bin(graph.bytes), ids(heads)))
            }

            is Want -> {
                tagged(3, ids(ids))
            }

            is Events -> {
                tagged(4, MsgPack.array(events.map(MsgPack::bin)))
            }

            is History -> {
                tagged(5, MsgPack.array(MsgPack.bin(graph.bytes), ids(before), MsgPack.uint(limit)))
            }

            is WantBlob -> {
                tagged(6, MsgPack.bin(blob.bytes))
            }

            is NoBlob -> {
                tagged(7, MsgPack.bin(blob.bytes))
            }

            is Facts -> {
                tagged(
                    8,
                    MsgPack.array(MsgPack.array(facts.map { (s, v) -> MsgPack.array(s.encode(), v.encode()) }), MsgPack.bool(all)),
                )
            }

            is Call -> {
                tagged(
                    9,
                    MsgPack.array(
                        MsgPack.bin(friend.bytes),
                        when (action) {
                            is CallAction.Connect -> MsgPack.array(MsgPack.uint(0), MsgPack.bool(action.video))
                            CallAction.HangUp -> MsgPack.uint(1)
                        },
                    ),
                )
            }

            is Read -> {
                tagged(
                    10,
                    MsgPack.array(
                        marks.map { m ->
                            MsgPack.array(MsgPack.bin(m.graph.bytes), MsgPack.uint(m.rank), MsgPack.bin(m.event.bytes))
                        },
                    ),
                )
            }
        }

    companion object {
        const val PROTOCOL_VERSION: Long = 1

        /** Feature bit in [Hello]. We preserve unknown bits to forward features from newer devices. */
        const val ACCOUNT_SYNC: Long = 1

        val hello: Hello = Hello(PROTOCOL_VERSION.toULong(), ACCOUNT_SYNC.toULong())

        fun syncsAccounts(features: ULong): Boolean = features and ACCOUNT_SYNC.toULong() != 0uL

        private fun tagged(
            tag: Long,
            payload: Bytes,
        ): Bytes = MsgPack.array(MsgPack.uint(tag), payload)

        private fun ids(ids: List<EventId>): Bytes = MsgPack.array(ids.map { MsgPack.bin(it.bytes) })

        /** Decode a message. Return null for a message this version doesn't know. */
        fun decode(bytes: Bytes): Result<SessionMessage?> =
            MsgPack.decodeExact(bytes) {
                variant<Known<SessionMessage?>>({ tag ->
                    val message: SessionMessage? =
                        when (tag) {
                            0uL -> {
                                field { fields { Hello(field { uint() }, field { uint() }) } }
                            }

                            1uL -> {
                                Summary(
                                    field { list { tuple { GraphId(field { key() }) to HeadsDigest(field { key() }) } } },
                                )
                            }

                            2uL -> {
                                field { fields { Heads(GraphId(field { key() }), field { eventIds() }) } }
                            }

                            3uL -> {
                                Want(field { eventIds() })
                            }

                            4uL -> {
                                Events(field { list { bin() } })
                            }

                            5uL -> {
                                field { fields { History(GraphId(field { key() }), field { eventIds() }, field { uint() }) } }
                            }

                            6uL -> {
                                WantBlob(BlobId(field { key() }))
                            }

                            7uL -> {
                                NoBlob(BlobId(field { key() }))
                            }

                            8uL -> {
                                field {
                                    fields {
                                        Facts(
                                            field { list { tuple { field { Subject.read(this) } to field { Value.read(this) } } } },
                                            field { bool() },
                                        )
                                    }
                                }
                            }

                            9uL -> {
                                field {
                                    fields {
                                        val friend = PublicKey(field { key() })
                                        field { callAction() }?.let { Call(friend, it) }
                                    }
                                }
                            }

                            10uL -> {
                                Read(
                                    field {
                                        list {
                                            tuple {
                                                ReadMark(
                                                    GraphId(field { key() }),
                                                    field { uint() },
                                                    EventId(field { key() }),
                                                )
                                            }
                                        }
                                    },
                                )
                            }

                            else -> {
                                return@variant null
                            }
                        }
                    Known(message)
                }, { Known(null) }).value
            }

        private fun Reader.eventIds(): List<EventId> = list { EventId(key()) }

        private fun Reader.callAction(): CallAction? =
            variant({ tag -> if (tag == 0uL) Known(CallAction.Connect(field { bool() })) else null }, { tag ->
                Known(if (tag == 1uL) CallAction.HangUp else null)
            }).value
    }
}
