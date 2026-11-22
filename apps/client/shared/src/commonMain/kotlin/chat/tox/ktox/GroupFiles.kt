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
 * Files in a group, shared with Tox.Share. A member announces a file by the hash of the info, and the others fetch the
 * chunks from any member that has them. There's one [Share] per group, by group number in Tox. A file is a group
 * message with a file, which also keeps the info, so after a restart we seed whole files and go on with the rest. It
 * runs on the Tox thread. [send] gives a packet to Tox, for one peer or for all (null).
 */
internal class GroupFiles(
    private val files: File,
    private val store: Store,
    private val send: (group: Int, peer: Int?, Packet) -> Unit,
    /** Callback for a changed group file. */
    private val changed: (GroupMessage) -> Unit,
    /** Callback for a new file from a peer, for the chat. It fills in the sender. */
    private val arrived: (group: Int, peer: Int, GroupMessage) -> GroupMessage?,
) {
    private class Group(
        val id: GroupId,
        val share: Share<Int>,
    ) {
        /** The source peer of each shared file. */
        val from = HashMap<FileId, Int>()

        /** Progress of the files coming now. */
        val done = HashMap<FileId, Long>()
    }

    private val groups = HashMap<Int, Group>()

    /** Whether transfers run, which want ticks every few milliseconds. */
    val busy: Boolean get() = groups.values.any { it.share.busy }

    private fun now() = System.nanoTime() / NANOS

    /** The group with Tox number [number]. A new one seeds the whole files and goes on with the rest. */
    private fun group(
        number: Int,
        id: GroupId,
    ): Group =
        groups.getOrPut(number) {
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

    /** A peer's custom packet. */
    fun received(
        number: Int,
        id: GroupId,
        peer: Int,
        private: Boolean,
        data: ByteArray,
        autoAccept: Long,
    ) {
        val group = group(number, id)
        handle(
            number,
            group,
            group.share.receive(now(), peer, if (private) Channel.PRIVATE else Channel.PUBLIC, Bytes.of(data)),
            autoAccept,
        )
    }

    fun tick(autoAccept: Long) {
        for ((number, group) in groups) handle(number, group, group.share.tick(now()), autoAccept)
    }

    fun joined(
        number: Int,
        id: GroupId,
    ) = group(number, id).share.joined(now())

    fun left(
        number: Int,
        peer: Int,
    ) = groups[number]?.share?.leave(peer)

    /** We left the group: its transfers stop. */
    fun gone(number: Int) {
        groups.remove(number)
    }

    /** Shares our file in [message], which is in the group already. [info] names its chunks. */
    fun share(
        number: Int,
        id: GroupId,
        message: GroupMessage,
        info: Info,
    ) {
        val group = group(number, id)
        store.setGroupFileHash(message.id, info.hash)
        store.setGroupFile(message.id, message.file ?: return, info.encode())
        handle(number, group, group.share.share(Random.Default.nextInt().toUInt(), info), 0)
    }

    /** Fetches a file the user accepted. */
    fun accept(
        number: Int,
        id: GroupId,
        message: GroupMessage,
    ) {
        val group = group(number, id)
        val (_, bytes) = store.groupFile(id, hashOf(message) ?: return) ?: return
        val info = bytes?.let { Info.decode(it) } ?: return
        val file = message.file ?: return
        val peer = group.from[info.hash]
        if (peer != null) group.share.download(peer, info.hash) else group.share.fetch(info)
        update(group, message.copy(file = file.copy(state = FileState.ACTIVE)), info)
    }

    /** Stops fetching a file, for good. */
    fun cancel(
        number: Int,
        id: GroupId,
        message: GroupMessage,
    ) {
        val group = group(number, id)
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
        number: Int,
        group: Group,
        outputs: List<Share.Output<Int>>,
        autoAccept: Long,
    ) {
        for (o in outputs) {
            when (o) {
                is Share.Output.Send -> {
                    send(number, o.peer, o.packet)
                }

                is Share.Output.SendAll -> {
                    send(number, null, o.packet)
                }

                is Share.Output.Shared -> {
                    group.from[o.fid] = o.peer
                    if (store.groupFile(group.id, o.fid) != null) continue
                    val message =
                        GroupMessage(
                            MessageId(0),
                            group.id,
                            "",
                            "",
                            false,
                            false,
                            false,
                            "",
                            System.currentTimeMillis(),
                            true,
                            file = FileTransfer("", 0, FileState.OFFERED, 0, File(files, randomHex(DIR_ID))),
                        )
                    val shown = arrived(number, o.peer, message) ?: continue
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
                    file.file.parentFile.mkdirs()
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
                    handle(number, group, group.share.sendChunk(now(), o.peer, o.fid, o.chunk, Bytes.of(chunk)), autoAccept)
                }

                is Share.Output.Finished -> {
                    val (message, _) = store.groupFile(group.id, o.fid) ?: continue
                    val file = message.file ?: continue
                    group.done.remove(o.fid)
                    update(group, message.copy(file = file.copy(state = FileState.DONE, done = file.size)), null)
                }

                // Group history isn't kept as Tox.Share sends it.
                is Share.Output.HistoryWanted, is Share.Output.HistoryCame -> {}
            }
        }
    }

    companion object {
        /** Data per lossy group packet: the largest custom packet, less 4. */
        const val MAX_DATA = 1373 - 4

        private const val NANOS = 1e9

        /** Bytes of randomness in the name of each file's directory. */
        private const val DIR_ID = 8

        /** The info of [file] for Tox.Share, named [name], with the SHA-1 hash of each chunk. */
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
                    val n = input.readNBytes(buffer, 0, buffer.size)
                    if (n <= 0) break
                    hashes.add(sha1(Bytes.of(buffer.copyOf(n))))
                }
            }
            return Info(Bytes.ofUtf8(name), size, chunk, Bytes.concat(hashes))
        }
    }
}
