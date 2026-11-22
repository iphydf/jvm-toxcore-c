package chat.tox.ktox

import chat.tox.sync.BlobId
import chat.tox.sync.Bytes
import chat.tox.sync.Frame
import im.tox.tox4j.core.data.ToxFileId
import im.tox.tox4j.core.data.ToxFileNumber
import im.tox.tox4j.core.data.ToxFriendNumber
import im.tox.tox4j.core.enums.ToxFileControl
import im.tox.tox4j.core.exceptions.ToxFileControlException
import im.tox.tox4j.core.exceptions.ToxFileSendChunkException
import im.tox.tox4j.core.exceptions.ToxFileSendException
import im.tox.tox4j.impl.jni.ToxCoreImpl
import java.io.File
import java.io.RandomAccessFile

/**
 * Blob transfers between a home and the devices: Tox file transfers of a special kind with the blob ID as file ID. We
 * take only blobs we asked that friend for, and keep one only if its SHA-256 matches. They arrive in [dir], named by
 * blob ID. It runs on the Tox thread.
 */
internal class BlobTransfers(
    private val dir: File,
) {
    lateinit var tox: ToxCoreImpl

    private class Fetch(
        val blob: BlobId,
        val part: File,
        val size: Long,
    ) {
        val file = RandomAccessFile(part, "rw")
        var done = 0L
    }

    private data class Key(
        val friend: ToxFriendNumber,
        val file: ToxFileNumber,
    )

    /** Blobs asked of each friend and not here yet. */
    private val wanted = HashMap<ToxFriendNumber, HashSet<BlobId>>()
    private val fetching = HashMap<Key, Fetch>()
    private val serving = HashMap<Key, RandomAccessFile>()

    /** The file of a blob that came. */
    fun file(blob: BlobId) = File(dir, blob.bytes.hex())

    fun here(blob: BlobId) = file(blob).exists()

    /** Notes that we asked [friend] for [blob]. Returns false if we have it, or asked for it already. */
    fun want(
        friend: ToxFriendNumber,
        blob: BlobId,
    ): Boolean = !here(blob) && wanted.values.none { blob in it } && wanted.getOrPut(friend) { HashSet() }.add(blob)

    fun asked(blob: BlobId) = wanted.values.any { blob in it }

    /** The friend doesn't have it. */
    fun notThere(
        friend: ToxFriendNumber,
        blob: BlobId,
    ) {
        wanted[friend]?.remove(blob)
    }

    /** How much of [blob] has come so far, while it comes. */
    fun progress(blob: BlobId): Long? = fetching.values.firstOrNull { it.blob == blob }?.done

    /** Takes a file transfer if it's a blob we asked [friend] for. Returns whether it was a blob transfer. */
    fun offered(
        friend: ToxFriendNumber,
        file: ToxFileNumber,
        kind: Int,
        size: Long,
    ): Boolean {
        if (kind != BLOB_KIND) return false
        val blob = BlobId(Bytes.of(tox.fileGetFileId(friend, file).toByteArray()))
        if (blob !in wanted[friend].orEmpty() || here(blob) || size < 0) {
            runCatching { tox.fileControl(friend, file, ToxFileControl.CANCEL) }
            return true
        }
        dir.mkdirs()
        val part = File(dir, "${blob.bytes.hex()}.part")
        part.delete()
        fetching[Key(friend, file)] = Fetch(blob, part, size)
        try {
            tox.fileControl(friend, file, ToxFileControl.RESUME)
        } catch (_: ToxFileControlException) {
            fetching.remove(Key(friend, file))?.file?.close()
        }
        return true
    }

    /** A chunk of a blob. At the end, gives the blob and whether it came whole and right. */
    fun chunk(
        friend: ToxFriendNumber,
        file: ToxFileNumber,
        position: Long,
        data: ByteArray,
    ): Pair<BlobId, Boolean>? {
        val key = Key(friend, file)
        val fetch = fetching[key] ?: return null
        if (data.isNotEmpty()) {
            fetch.file.seek(position)
            fetch.file.write(data)
            fetch.done = maxOf(fetch.done, position + data.size)
            return null
        }
        fetching.remove(key)
        fetch.file.close()
        wanted[friend]?.remove(fetch.blob)
        // Only the bytes asked for: anything else counts as missing.
        val ok = fetch.done == fetch.size && sha256(fetch.part) == fetch.blob.bytes && fetch.part.renameTo(file(fetch.blob))
        if (!ok) fetch.part.delete()
        return fetch.blob to ok
    }

    fun isChunk(
        friend: ToxFriendNumber,
        file: ToxFileNumber,
    ) = Key(friend, file) in fetching

    /** A transfer was cancelled. Gives the blob that won't come, if it was one coming. */
    fun cancelled(
        friend: ToxFriendNumber,
        file: ToxFileNumber,
    ): BlobId? {
        val key = Key(friend, file)
        serving.remove(key)?.close()
        val fetch = fetching.remove(key) ?: return null
        fetch.file.close()
        fetch.part.delete()
        wanted[friend]?.remove(fetch.blob)
        return fetch.blob
    }

    fun isServing(
        friend: ToxFriendNumber,
        file: ToxFileNumber,
    ) = Key(friend, file) in serving

    /** Sends [friend] the blob in [file]. Returns false if toxcore wouldn't. */
    fun serve(
        friend: ToxFriendNumber,
        blob: BlobId,
        file: File,
    ): Boolean =
        try {
            val number =
                tox.fileSend(
                    friend,
                    BLOB_KIND,
                    file.length(),
                    ToxFileId(blob.bytes.toByteArray()),
                    blob.bytes.hex().encodeToByteArray(),
                )
            serving[Key(friend, number)] = RandomAccessFile(file, "r")
            true
        } catch (_: ToxFileSendException) {
            false
        }

    /** toxcore asks for the next chunk of a blob we send. */
    fun request(
        friend: ToxFriendNumber,
        file: ToxFileNumber,
        position: Long,
        length: Int,
    ) {
        val key = Key(friend, file)
        val source = serving[key] ?: return
        if (length == 0) {
            serving.remove(key)?.close()
            return
        }
        val chunk = ByteArray(length)
        source.seek(position)
        source.readFully(chunk)
        try {
            tox.fileSendChunk(friend, file, position, chunk)
        } catch (_: ToxFileSendChunkException) {
            // toxcore asks again.
        }
    }

    /** The friend went offline: the transfers stop, and the next session asks again. */
    fun stop(friend: ToxFriendNumber) {
        for (key in fetching.keys.filter { it.friend == friend }) {
            fetching.remove(key)?.let {
                it.file.close()
                it.part.delete()
            }
        }
        for (key in serving.keys.filter { it.friend == friend }) serving.remove(key)?.close()
        wanted.remove(friend)
    }

    fun stopAll() = (fetching.keys.map { it.friend } + serving.keys.map { it.friend }).toSet().forEach(::stop)

    companion object {
        /** Tox file transfers of this kind carry blobs. */
        const val BLOB_KIND = Frame.PACKET_ID
    }
}
