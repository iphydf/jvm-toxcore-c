package chat.tox.ktox

import chat.tox.share.Channel
import chat.tox.share.FileId
import chat.tox.share.Info
import chat.tox.share.Packet
import chat.tox.share.Share
import chat.tox.sync.Bytes
import chat.tox.sync.sha1
import java.io.File
import java.io.RandomAccessFile
import kotlin.random.Random

/**
 * Share group files over Tox.Share. A peer announces a file using the info hash. Other peers download chunks from
 * peers storing those chunks. This class maps group IDs to [Share] instances.
 *
 * A shared file maps to a group message storing file info. After a restart we can seed complete files and resume
 * partial transfers.
 *
 * This class runs on the Tox thread. [send] forwards a packet to Tox. A `null` peer broadcasts to all peers.
 */
internal class GroupFiles(
    private val files: File,
    private val store: Store,
    private val send: (group: GroupId, peer: Int?, Packet) -> Unit,
    private val changed: (GroupMessage) -> Unit,
    /** Add a new file from a peer to the chat, filling in the sender. Return `null` if we ignore the peer. */
    private val arrived: (group: GroupId, peer: Int, GroupMessage) -> GroupMessage?,
) {
    private class Group(
        val id: GroupId,
        val share: Share<Int>,
    ) {
        /** The source peer of each shared file. */
        val from = HashMap<FileId, Int>()

        /** Bytes received of each incoming file. */
        val done = HashMap<FileId, Long>()
    }

    private val groups = HashMap<GroupId, Group>()

    /** True while transfers run. They need a tick every few milliseconds. */
    val busy: Boolean get() = groups.values.any { it.share.busy }

    private fun now() = System.nanoTime() / NANOS

    /** Get the group [id]. For a new group, seed the complete files and continue the rest. */
    private fun group(id: GroupId): Group =
        groups.getOrPut(id) {
            val share = Share<Int>(now(), MAX_DATA, Random.Default)
            for ((message, bytes) in store.groupFiles(id)) {
                val info = Info.decode(bytes) ?: continue
                when (message.file?.state) {
                    FileState.DONE -> {
                        share.seed(info)
                    }

                    FileState.ACTIVE -> {
                        share.fetch(info)
                    }

                    else -> {}
                }
            }
            Group(id, share)
        }

    /** Handle a custom packet from a peer. */
    fun received(
        id: GroupId,
        peer: Int,
        private: Boolean,
        data: ByteArray,
        autoAccept: Long,
    ) {
        val group = group(id)
        handle(
            group,
            group.share.receive(now(), peer, if (private) Channel.PRIVATE else Channel.PUBLIC, Bytes.of(data)),
            autoAccept,
        )
    }

    fun tick(autoAccept: Long) {
        for (group in groups.values) handle(group, group.share.tick(now()), autoAccept)
    }

    fun joined(id: GroupId) = group(id).share.joined(now())

    fun left(
        id: GroupId,
        peer: Int,
    ) = groups[id]?.share?.leave(peer)

    /** Stop the transfers of a group that we left. */
    fun gone(id: GroupId) {
        groups.remove(id)
    }

    /** Share our file in [message], which is in the group already. [info] lists its chunks. */
    fun share(
        id: GroupId,
        message: GroupMessage,
        info: Info,
    ) {
        val group = group(id)
        store.setGroupFileHash(message.id, info.hash)
        store.setGroupFile(message.id, message.file ?: return, info.encode())
        handle(group, group.share.share(Random.Default.nextInt().toUInt(), info), 0)
    }

    /** Fetch a file that the user accepted. */
    fun accept(
        id: GroupId,
        message: GroupMessage,
    ) {
        val group = group(id)
        val (_, bytes) = store.groupFile(id, hashOf(message) ?: return) ?: return
        val info = bytes?.let { Info.decode(it) } ?: return
        val file = message.file ?: return
        val peer = group.from[info.hash]
        if (peer != null) group.share.download(peer, info.hash) else group.share.fetch(info)
        update(group, message.copy(file = file.copy(state = FileState.ACTIVE)), info)
    }

    /** Stop fetching a file for good. */
    fun cancel(
        id: GroupId,
        message: GroupMessage,
    ) {
        val group = group(id)
        val hash = hashOf(message) ?: return
        val file = message.file ?: return
        group.share.pause(hash)
        group.done.remove(hash)
        if (!message.outgoing) file.file.delete()
        update(group, message.copy(file = file.copy(state = FileState.CANCELLED)), null)
    }

    private fun hashOf(message: GroupMessage): FileId? = store.groupFileHash(message.id)

    private fun update(
        group: Group,
        message: GroupMessage,
        info: Info?,
    ) {
        val file = message.file ?: return
        val old = store.groupFile(group.id, hashOf(message) ?: return)?.second
        store.setGroupFile(message.id, file, info?.encode() ?: old)
        changed(message)
    }

    private fun handle(
        group: Group,
        outputs: List<Share.Output<Int>>,
        autoAccept: Long,
    ) {
        for (o in outputs) {
            when (o) {
                is Share.Output.Send -> {
                    send(group.id, o.peer, o.packet)
                }

                is Share.Output.SendAll -> {
                    send(group.id, null, o.packet)
                }

                is Share.Output.Shared -> {
                    group.from[o.fid] = o.peer
                    if (store.groupFile(group.id, o.fid) != null) continue
                    val message =
                        GroupMessage(
                            GroupMessageId(0),
                            group.id,
                            null,
                            "",
                            false,
                            false,
                            false,
                            "",
                            System.currentTimeMillis(),
                            true,
                            file = FileTransfer("", 0, FileState.OFFERED, 0, File(files, randomHex(DIR_ID))),
                        )
                    val shown = arrived(group.id, o.peer, message) ?: continue
                    store.setGroupFileHash(shown.id, o.fid)
                    group.share.learn(o.peer, o.fid)
                }

                is Share.Output.Learned -> {
                    val (message, _) = store.groupFile(group.id, o.fid) ?: continue
                    val file = message.file ?: continue
                    val name =
                        safeName(
                            o.info.name
                                .toByteArray()
                                .decode(),
                        )
                    val size = o.info.size.toLong()
                    val wanted = size <= autoAccept && file.state == FileState.OFFERED
                    if (wanted) group.from[o.fid]?.let { group.share.download(it, o.fid) }
                    val learned = FileTransfer(name, size, if (wanted) FileState.ACTIVE else file.state, file.done, File(file.file, name))
                    update(group, message.copy(file = learned), o.info)
                }

                is Share.Output.Chunk -> {
                    val (message, bytes) = store.groupFile(group.id, o.fid) ?: continue
                    val info = bytes?.let { Info.decode(it) } ?: continue
                    val file = message.file ?: continue
                    file.file.parentFile?.mkdirs()
                    RandomAccessFile(file.file, "rw").use {
                        it.seek(o.chunk.toLong() * info.chunkSize.toLong())
                        it.write(o.bytes.toByteArray())
                    }
                    val done = (group.done[o.fid] ?: file.done) + o.bytes.size
                    group.done[o.fid] = done
                    changed(message.copy(file = file.copy(done = done)))
                }

                is Share.Output.ChunkWanted -> {
                    val (message, bytes) = store.groupFile(group.id, o.fid) ?: continue
                    val info = bytes?.let { Info.decode(it) } ?: continue
                    val file = message.file?.file?.takeIf { it.exists() } ?: continue
                    val chunk = ByteArray(info.chunkLength(o.chunk))
                    RandomAccessFile(file, "r").use {
                        it.seek(o.chunk.toLong() * info.chunkSize.toLong())
                        it.readFully(chunk)
                    }
                    handle(group, group.share.sendChunk(now(), o.peer, o.fid, o.chunk, Bytes.of(chunk)), autoAccept)
                }

                is Share.Output.Finished -> {
                    val (message, _) = store.groupFile(group.id, o.fid) ?: continue
                    val file = message.file ?: continue
                    group.done.remove(o.fid)
                    update(group, message.copy(file = file.copy(state = FileState.DONE, done = file.size)), null)
                }

                // We don't keep group history for Tox.Share, so we ignore these.
                is Share.Output.HistoryWanted, is Share.Output.HistoryCame -> {}
            }
        }
    }

    companion object {
        /** Data per lossy group packet: the largest custom packet, less 4. */
        const val MAX_DATA = 1373 - 4

        private const val NANOS = 1e9

        /** The number of random bytes in a file's directory name. */
        private const val DIR_ID = 8

        /** Make the info of [file] for Tox.Share, named [name], with the SHA-1 hash of each chunk. */
        fun infoOf(
            file: File,
            name: String,
        ): Info {
            val size = file.length().toULong()
            val chunk = Info.chunkSizeFor(size)
            val hashes = mutableListOf<Bytes>()
            file.inputStream().use { input ->
                val buffer = ByteArray(chunk.toInt())
                while (true) {
                    var n = 0
                    while (n < buffer.size) {
                        val read = input.read(buffer, n, buffer.size - n)
                        if (read < 0) break
                        n += read
                    }
                    if (n == 0) break
                    hashes.add(sha1(Bytes.of(buffer.copyOf(n))))
                }
            }
            return Info(Bytes.ofUtf8(name), size, chunk, Bytes.concat(hashes))
        }
    }
}
