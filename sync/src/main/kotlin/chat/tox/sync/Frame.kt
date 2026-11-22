package chat.tox.sync

/**
 * Split sync messages into Tox custom lossless packets and reassemble incoming
 * frames.
 */
object Frame {
    const val PACKET_ID: Int = 0xb0

    const val MAX_MESSAGE: Int = 1024 * 1024

    private const val FLAG_FINAL = 1
    private const val FLAG_FIRST = 2

    /** A Tox custom packet allows at most 1373 bytes minus 2 header bytes. */
    private const val MAX_PAYLOAD = 1373 - 2

    /** Split a message into frames. We set [FLAG_FIRST] on the first frame and [FLAG_FINAL] on the last. */
    fun frames(message: Bytes): List<Bytes> {
        val chunks = (0 until message.size step MAX_PAYLOAD).map { message.slice(it, minOf(it + MAX_PAYLOAD, message.size)) }
        return chunks.mapIndexed { i, chunk ->
            val flags = (if (i == 0) FLAG_FIRST else 0) or (if (i == chunks.size - 1) FLAG_FINAL else 0)
            Bytes.of(PACKET_ID, flags) + chunk
        }
    }

    /** Joins frames back into messages. If a message is too long, we drop the rest of its frames. */
    class Reassembler {
        private val parts = mutableListOf<Bytes>()
        private var size = 0
        private var dropping = false

        /**
         * Add a packet. Return the message once its final frame has arrived.
         * Fails for packets of other protocols and for messages that are too
         * long.
         */
        fun push(packet: Bytes): Result<Bytes?> {
            if (packet.size < 2 || (packet[0].toInt() and 0xff) != PACKET_ID) return Result.failure(DecodeError("Not a sync packet"))
            val flags = packet[1].toInt()
            val payload = packet.slice(2, packet.size)
            val final = flags and FLAG_FINAL != 0
            if (flags and FLAG_FIRST != 0) reset(false)
            return when {
                // Rest of a message that was too long.
                dropping -> {
                    reset(!final)
                    Result.success(null)
                }

                size + payload.size > MAX_MESSAGE -> {
                    reset(!final)
                    Result.failure(DecodeError("Sync message too long"))
                }

                final -> {
                    parts.add(payload)
                    val message = Bytes.concat(parts)
                    reset(false)
                    Result.success(message)
                }

                else -> {
                    parts.add(payload)
                    size += payload.size
                    Result.success(null)
                }
            }
        }

        private fun reset(drop: Boolean) {
            parts.clear()
            size = 0
            dropping = drop
        }
    }
}
