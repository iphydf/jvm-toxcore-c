package chat.tox.ktox

import chat.tox.sync.BlobId
import chat.tox.sync.Bytes
import chat.tox.sync.Frame
import im.tox.tox4j.core.data.ToxFileId
import im.tox.tox4j.core.data.ToxFileNumber
import im.tox.tox4j.core.data.ToxFriendNumber
import im.tox.tox4j.core.enums.ToxFileControl
import im.tox.tox4j.core.exceptions.ToxFileControlException
import im.tox.tox4j.core.exceptions.ToxFileGetException
import im.tox.tox4j.core.exceptions.ToxFileSendChunkException
import im.tox.tox4j.core.exceptions.ToxFileSendException
import im.tox.tox4j.impl.jni.ToxCoreImpl
import java.io.File
import java.io.RandomAccessFile

/**
 * Blob transfers between a home and the devices. These are Tox file transfers of a special kind, with the blob ID as
 * the file ID. We only take blobs that we asked the sending friend for. We only keep a blob if its SHA-256 is the
 * blob ID. Blobs arrive in [dir], named by blob ID. This runs on the Tox thread.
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

    /** The blobs that we asked each friend for and don't have yet. */
    private val wanted = HashMap<ToxFriendNumber, HashSet<BlobId>>()
    private val fetching = HashMap<Key, Fetch>()
    private val serving = HashMap<Key, RandomAccessFile>()

    /** Get the file of a blob that has arrived. */
    fun file(blob: BlobId) = File(dir, blob.bytes.hex())

    fun here(blob: BlobId) = file(blob).exists()

    /** Remember that we asked [friend] for [blob]. Return false if we have it or asked for it already. */
    fun want(
        friend: ToxFriendNumber,
        blob: BlobId,
    ): Boolean = !here(blob) && wanted.values.none { blob in it } && wanted.getOrPut(friend) { HashSet() }.add(blob)

    fun asked(blob: BlobId) = wanted.values.any { blob in it }

    /** Forget that we asked [friend] for [blob], because they don't have it. */
    fun notThere(
        friend: ToxFriendNumber,
        blob: BlobId,
    ) {
        wanted[friend]?.remove(blob)
    }

    /** Get the number of bytes of [blob] received so far, or `null` if we're not fetching it. */
    fun progress(blob: BlobId): Long? = fetching.values.firstOrNull { it.blob == blob }?.done

    /**
     * Accept a file transfer if it's a blob that we asked [friend] for. Return true if it's a blob, even one we didn't
     * ask for.
     */
    fun offered(
        friend: ToxFriendNumber,
        file: ToxFileNumber,
        kind: Int,
        size: Long,
    ): Boolean {
        if (kind != BLOB_KIND) return false
        val blob =
            try {
                BlobId(Bytes.of(tox.fileGetFileId(friend, file).toByteArray()))
            } catch (_: ToxFileGetException) {
                // The friend cancelled the offer or went offline in the same iteration. There's nothing to take.
                return true
            }
        if (blob !in wanted[friend].orEmpty() || here(blob) || size < 0) {
            try {
                tox.fileControl(friend, file, ToxFileControl.CANCEL)
            } catch (_: ToxFileControlException) {
                // The friend may have cancelled the offer or gone offline in the same iteration.
            }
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

    /** Write a chunk of a blob. After the last chunk, return the blob and whether it arrived complete and correct. */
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
        // Keep the blob only if it has the size and hash that we asked for. Otherwise, it counts as missing.
        val ok = fetch.done == fetch.size && sha256(fetch.part) == fetch.blob.bytes && fetch.part.renameTo(file(fetch.blob))
        if (!ok) fetch.part.delete()
        return fetch.blob to ok
    }

    fun isChunk(
        friend: ToxFriendNumber,
        file: ToxFileNumber,
    ) = Key(friend, file) in fetching

    /** Handle a cancelled transfer. Return the blob that we were fetching, if any. */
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

    /** Send [friend] the blob in [file]. Return false if toxcore refused. */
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

    /** Send the next chunk of a blob that toxcore asks for. */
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
            // toxcore will ask again.
        }
    }

    /** Stop the transfers with [friend] when they go offline. We ask again in the next session. */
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
