package chat.tox.share

import chat.tox.sync.Bytes
import java.io.ByteArrayOutputStream

@JvmInline
value class FileKind(
    val kind: UInt,
) {
    companion object {
        // The kinds current clients send (the old numbering in ngcft1_file_kind.hpp).
        val SHA1_INFO = FileKind(9u)
        val SHA1_CHUNK = FileKind(13u)
        val HISTORY_RANGE = FileKind(0x0f02u)
    }
}

/** Picked by the sender, per peer: 0 to 255. */
typealias TransferId = Int

enum class Channel { PUBLIC, PRIVATE }

/**
 * Packets of Green-Sky's NGC extensions (ngcext in solanaceae_ngc_ft1), sent
 * as group custom packets: file transfers (FT1) and participation
 * announcements (PC1). Numbers are little-endian.
 */
sealed class Packet {
    data class Request(
        val kind: FileKind,
        val id: Bytes,
    ) : Packet()

    /** Starts sending a file of this size (0 for unknown). */
    data class Init(
        val kind: FileKind,
        val size: ULong,
        val transfer: TransferId,
        val id: Bytes,
    ) : Packet()

    /** [Init] with feature flags. */
    data class Init2(
        val kind: FileKind,
        val size: ULong,
        val transfer: TransferId,
        val flags: Int,
        val id: Bytes,
    ) : Packet()

    /**
     * Accepts a transfer, with the most data each [Data] may carry and feature
     * flags.
     */
    data class InitAck(
        val transfer: TransferId,
        val maxData: Int,
        val flags: Int,
    ) : Packet()

    data class Data(
        val transfer: TransferId,
        val seq: Int,
        val data: Bytes,
    ) : Packet()

    data class DataAck(
        val transfer: TransferId,
        val seqs: List<Int>,
    ) : Packet()

    /** Shares a file in the group, with the message's ID. */
    data class Message(
        val messageId: UInt,
        val kind: FileKind,
        val id: Bytes,
    ) : Packet()

    /** Indices of the chunks the sender has. */
    data class Have(
        val kind: FileKind,
        val id: Bytes,
        val chunks: List<UInt>,
    ) : Packet()

    /** Which chunks the sender has, from the first one's index on, a bit each. */
    data class Bitset(
        val kind: FileKind,
        val id: Bytes,
        val first: UInt,
        val bits: Bytes,
    ) : Packet()

    data class HaveAll(
        val kind: FileKind,
        val id: Bytes,
    ) : Packet()

    /** The sender takes part in this (PC1). */
    data class Announce(
        val id: Bytes,
    ) : Packet()

    private enum class Kind(
        /** The one-byte ID current clients send. */
        val oldId: Int,
        /** The ID after [NEW_PREFIX] in the newer two-byte form. */
        val newId: Int,
    ) {
        REQUEST(0x88, 0x00),
        INIT(0x89, 0x01),
        INIT2(0x91, 0x02),
        INIT_ACK(0x8a, 0x03),
        DATA(0x8b, 0x04),
        DATA_ACK(0x8c, 0x05),
        MESSAGE(0x8d, 0x06),
        HAVE(0x8e, 0x07),
        BITSET(0x8f, 0x08),
        HAVE_ALL(0x90, 0x09),
        ANNOUNCE(0xa0, 0x10),
    }

    private val kindOf: Kind
        get() =
            when (this) {
                is Request -> Kind.REQUEST
                is Init -> Kind.INIT
                is Init2 -> Kind.INIT2
                is InitAck -> Kind.INIT_ACK
                is Data -> Kind.DATA
                is DataAck -> Kind.DATA_ACK
                is Message -> Kind.MESSAGE
                is Have -> Kind.HAVE
                is Bitset -> Kind.BITSET
                is HaveAll -> Kind.HAVE_ALL
                is Announce -> Kind.ANNOUNCE
            }

    val lossless: Boolean get() = this !is Data && this !is DataAck

    fun encode(): Bytes {
        val out = ByteArrayOutputStream()

        fun le(
            n: Long,
            width: Int,
        ) {
            for (i in 0 until width) out.write((n ushr (8 * i)).toInt() and 0xff)
        }

        fun kind(k: FileKind) = le(k.kind.toLong(), 4)

        fun bytes(b: Bytes) = out.write(b.toByteArray())

        fun sized(b: Bytes) {
            le(b.size.toLong(), 2)
            bytes(b)
        }
        out.write(kindOf.oldId)
        when (this) {
            is Request -> {
                kind(kind)
                bytes(id)
            }

            is Init -> {
                kind(kind)
                le(size.toLong(), 8)
                le(transfer.toLong(), 1)
                bytes(id)
            }

            is Init2 -> {
                kind(kind)
                le(size.toLong(), 8)
                le(transfer.toLong(), 1)
                le(flags.toLong(), 1)
                bytes(id)
            }

            // Without the flags when there are none, as Green-Sky's clients send it.
            is InitAck -> {
                le(transfer.toLong(), 1)
                le(maxData.toLong(), 2)
                if (flags != 0) le(flags.toLong(), 1)
            }

            is Data -> {
                le(transfer.toLong(), 1)
                le(seq.toLong(), 2)
                bytes(data)
            }

            is DataAck -> {
                le(transfer.toLong(), 1)
                seqs.forEach { le(it.toLong(), 2) }
            }

            is Message -> {
                le(messageId.toLong(), 4)
                kind(kind)
                bytes(id)
            }

            is Have -> {
                kind(kind)
                sized(id)
                chunks.forEach { le(it.toLong(), 4) }
            }

            is Bitset -> {
                kind(kind)
                sized(id)
                le(first.toLong(), 4)
                bytes(bits)
            }

            is HaveAll -> {
                kind(kind)
                bytes(id)
            }

            is Announce -> {
                bytes(id)
            }
        }
        return Bytes.of(out.toByteArray())
    }

    /** Reads little-endian fields, failing with null when cut short. */
    private class Body(
        val bytes: Bytes,
        var at: Int,
    ) {
        val empty: Boolean get() = at >= bytes.size

        fun le(width: Int): Long? {
            if (bytes.size - at < width) return null
            var n = 0L
            for (i in width - 1 downTo 0) n = (n shl 8) or (bytes[at + i].toLong() and 0xff)
            at += width
            return n
        }

        fun take(n: Int): Bytes? = if (bytes.size - at < n) null else bytes.slice(at, at + n).also { at += n }

        fun rest(): Bytes = bytes.slice(at, bytes.size).also { at = bytes.size }

        fun kind(): FileKind? = le(4)?.let { FileKind(it.toUInt()) }

        fun sized(): Bytes? = le(2)?.let { take(it.toInt()) }

        fun <T> untilEnd(read: () -> T?): List<T>? {
            val out = mutableListOf<T>()
            while (!empty) out.add(read() ?: return null)
            return out
        }
    }

    companion object {
        private const val NEW_PREFIX = 0x90

        /** What [InitAck] means when it leaves out the size, from before it had one. */
        private const val DEFAULT_MAX_DATA = 496

        /**
         * Null for packets that aren't ours, are cut short, or came on a
         * channel they can't come on. The one-byte IDs are tried first, as
         * ngcext does, so a two-byte packet starting with [NEW_PREFIX] that
         * also reads as [HaveAll] is one.
         */
        fun decode(
            channel: Channel,
            bytes: Bytes,
        ): Packet? {
            fun withId(
                id: (Kind) -> Int,
                n: Int,
            ): Packet? {
                if (bytes.size < n) return null
                val i = bytes[n - 1].toInt() and 0xff
                val kind = Kind.entries.firstOrNull { id(it) == i } ?: return null
                if (!allowed(channel, kind)) return null
                return body(kind, Body(bytes, n))
            }
            return withId({ it.oldId }, 1)
                ?: if (bytes.size >= 1 && (bytes[0].toInt() and 0xff) == NEW_PREFIX) withId({ it.newId }, 2) else null
        }

        /** As ngcext checks them. */
        private fun allowed(
            channel: Channel,
            kind: Kind,
        ): Boolean =
            when (channel) {
                Channel.PUBLIC -> kind in setOf(Kind.REQUEST, Kind.MESSAGE, Kind.HAVE_ALL, Kind.ANNOUNCE)
                Channel.PRIVATE -> kind != Kind.MESSAGE
            }

        private fun body(
            kind: Kind,
            b: Body,
        ): Packet? =
            when (kind) {
                Kind.REQUEST -> {
                    b.kind()?.let { Request(it, b.rest()) }
                }

                Kind.INIT -> {
                    val k = b.kind()
                    val size = b.le(8)
                    val t = b.le(1)
                    if (k == null || size == null || t == null) null else Init(k, size.toULong(), t.toInt(), b.rest())
                }

                Kind.INIT2 -> {
                    val k = b.kind()
                    val size = b.le(8)
                    val t = b.le(1)
                    val flags = b.le(1)
                    if (k == null || size == null || t == null || flags == null) {
                        null
                    } else {
                        Init2(k, size.toULong(), t.toInt(), flags.toInt(), b.rest())
                    }
                }

                // Each field may be missing from the end, and more may follow.
                Kind.INIT_ACK -> {
                    b.le(1)?.let { t ->
                        val r = b.rest()
                        val (size, more) =
                            if (r.size >=
                                2
                            ) {
                                ((r[0].toInt() and 0xff) + 256 * (r[1].toInt() and 0xff)) to 2
                            } else {
                                DEFAULT_MAX_DATA to 0
                            }
                        InitAck(t.toInt(), size, if (r.size > more) r[more].toInt() and 0xff else 0)
                    }
                }

                Kind.DATA -> {
                    val t = b.le(1)
                    val seq = b.le(2)
                    if (t == null || seq == null) null else Data(t.toInt(), seq.toInt(), b.rest())
                }

                Kind.DATA_ACK -> {
                    b.le(1)?.let { t -> b.untilEnd { b.le(2)?.toInt() }?.let { DataAck(t.toInt(), it) } }
                }

                Kind.MESSAGE -> {
                    val m = b.le(4)
                    val k = b.kind()
                    if (m == null || k == null) null else Message(m.toUInt(), k, b.rest())
                }

                Kind.HAVE -> {
                    val k = b.kind()
                    val id = b.sized()
                    if (k == null || id == null) null else b.untilEnd { b.le(4)?.toUInt() }?.let { Have(k, id, it) }
                }

                Kind.BITSET -> {
                    val k = b.kind()
                    val id = b.sized()
                    val first = b.le(4)
                    if (k == null || id == null || first == null) null else Bitset(k, id, first.toUInt(), b.rest())
                }

                Kind.HAVE_ALL -> {
                    b.kind()?.let { k -> b.rest().takeIf { it.size > 0 }?.let { HaveAll(k, it) } }
                }

                Kind.ANNOUNCE -> {
                    Announce(b.rest())
                }
            }
    }
}
