package chat.tox.sync

/** Same on 2 devices exactly when they have the same heads. */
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
     * Answer or place it, with or without video. The home calls this device
     * once it's connected.
     */
    data class Connect(
        val video: Boolean,
    ) : CallAction()

    /** Ends it, or declines it while ringing. */
    data object HangUp : CallAction()
}

/** Messages of a sync session. */
sealed class SessionMessage {
    /** Version and features. */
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

    /** Encoded events, as stored. */
    data class Events(
        val events: List<Bytes>,
    ) : SessionMessage()

    /** Asks for ancestors of the events (up to the limit), newest first. */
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

    /** Live facts (not stored). The flag means it's all of them. */
    data class Facts(
        val facts: List<Pair<Subject, Value>>,
        val all: Boolean,
    ) : SessionMessage()

    /** From a device, about the call with a friend. */
    data class Call(
        val friend: PublicKey,
        val action: CallAction,
    ) : SessionMessage()

    /** `[tag, [fields]]`, or `[tag, field]` for one with a single field. */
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
        }

    companion object {
        const val PROTOCOL_VERSION: Long = 1

        /** Feature bit in [Hello]. We keep unknown bits, so a newer device's features pass through. */
        const val ACCOUNT_SYNC: Long = 1

        /**
         * Feature bit in the [Hello] of a home. The home takes events from
         * devices that it can't carry out, and answers them with
         * [Content.Refused]. Older homes drop such events, and the later events
         * of the device with them.
         */
        const val REFUSALS: Long = 2

        val hello: Hello = Hello(PROTOCOL_VERSION.toULong(), ACCOUNT_SYNC.toULong())

        /** A home's [Hello]. */
        val homeHello: Hello = Hello(PROTOCOL_VERSION.toULong(), (ACCOUNT_SYNC or REFUSALS).toULong())

        fun syncsAccounts(features: ULong): Boolean = features and ACCOUNT_SYNC.toULong() != 0uL

        fun refuses(features: ULong): Boolean = features and REFUSALS.toULong() != 0uL

        private fun tagged(
            tag: Long,
            payload: Bytes,
        ): Bytes = MsgPack.array(MsgPack.uint(tag), payload)

        private fun ids(ids: List<EventId>): Bytes = MsgPack.array(ids.map { MsgPack.bin(it.bytes) })

        /** Null for a message this version doesn't know. */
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
