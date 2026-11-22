package chat.tox.ktox

import chat.tox.sync.BlobId
import chat.tox.sync.Bytes
import chat.tox.sync.Content
import chat.tox.sync.Event
import chat.tox.sync.EventId
import chat.tox.sync.EventStore
import chat.tox.sync.Facts
import chat.tox.sync.Frame
import chat.tox.sync.GraphId
import chat.tox.sync.PublicKey
import chat.tox.sync.ReadMark
import chat.tox.sync.Session
import chat.tox.sync.SessionMessage
import chat.tox.sync.Subject
import chat.tox.sync.Value
import im.tox.tox4j.av.data.ToxAvBitRate
import im.tox.tox4j.core.ToxCoreEvent
import im.tox.tox4j.core.data.ToxFileId
import im.tox.tox4j.core.data.ToxFileNumber
import im.tox.tox4j.core.data.ToxFriendNumber
import im.tox.tox4j.core.enums.ToxConnection
import im.tox.tox4j.core.enums.ToxFileControl
import im.tox.tox4j.core.exceptions.ToxFriendCustomPacketException
import im.tox.tox4j.core.options.SavedataOptions
import im.tox.tox4j.impl.jni.ToxAvImpl
import im.tox.tox4j.impl.jni.ToxCoreImpl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * The home of an account for tests of linked devices. It runs the account's Tox and keeps the events in memory. It
 * accepts any device with the pairing [code], takes every event of a device, and writes the events a test asks for.
 * A real home also acts on device events through Tox, but tests do that themselves.
 */
internal class TestHome(
    network: TestNetwork,
) : AutoCloseable {
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "home").apply { isDaemon = true } }
    private val thread = executor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + thread)

    private val platform = TestPlatform("home")
    private val tox = ToxCoreImpl(toxOptions(network.settings, SavedataOptions.None, platform.toxLogLevel))
    private val av = ToxAvImpl(tox)
    val account = PublicKey(Bytes.of(tox.publicKey.toByteArray()))
    val address: String = tox.address.toByteArray().hex()
    val accountGraph = GraphId.account(account)

    private val code = randomHex(CODE_SIZE).lowercase()
    val pairingLink = "tox:$address?pair=$code"

    private val store = EventStore()

    /** The live facts for devices in session. */
    private var live = Facts()

    /** Home blob store and incoming device transfers. */
    private val blobs = HashMap<BlobId, ByteArray>()
    private val incoming = HashMap<ToxFileNumber, Pair<BlobId, ByteArrayOutputStream>>()
    private val outgoing = HashMap<ToxFileNumber, ByteArray>()

    private class Device(
        val key: PublicKey,
    ) {
        val frames = Frame.Reassembler()
        var on = false
    }

    private val devices = HashMap<ToxFriendNumber, Device>()

    /** Packets for each device that toxcore had no room for yet. */
    private val queues = HashMap<ToxFriendNumber, ArrayDeque<ByteArray>>()

    /** Cumulative list of accepted device events. */
    val taken = MutableStateFlow(listOf<Event>())

    /** The number of devices in session now. */
    val sessions = MutableStateFlow(0)

    /** Call requests from devices. */
    val calls = MutableStateFlow(listOf<SessionMessage.Call>())

    /** Read marks from devices. */
    val reads = MutableStateFlow(listOf<ReadMark>())

    init {
        bootstrap(tox, network.settings, network.nodes)
        scope.launch {
            while (isActive) {
                tox.iterate().forEach(::on)
                av.iterate()
                flush()
                delay(tox.iterationInterval.toLong())
            }
        }
    }

    override fun close() {
        runBlocking(thread) {
            scope.coroutineContext.job.cancelAndJoin()
            av.close()
            tox.close()
        }
        executor.shutdown()
    }

    suspend fun localNode(): Node = withContext(thread) { Node("127.0.0.1", tox.udpPort.value, emptyList(), tox.dhtId.toByteArray().hex()) }

    /** Write a new event by the home, and send it to the devices in session. */
    suspend fun write(
        graph: GraphId,
        content: Content,
        time: Long = now(),
    ): EventId =
        withContext(thread) {
            val (i, bytes) = store.create(graph, account, time, content)
            push(listOf(bytes))
            i
        }

    suspend fun fact(
        subject: Subject,
        value: Value,
    ) = write(accountGraph, Content.Fact(subject, value))

    /** Tell the devices what's true now. */
    suspend fun setLive(facts: List<Pair<Subject, Value>>) =
        withContext(thread) {
            live = Facts().apply { update(facts) }
            sendAll(SessionMessage.Facts(facts, true))
        }

    suspend fun hold(bytes: ByteArray): BlobId =
        withContext(thread) {
            val blob = BlobId.of(Bytes.of(bytes))
            blobs[blob] = bytes
            blob
        }

    suspend fun blob(blob: BlobId): ByteArray? = withContext(thread) { blobs[blob] }

    /** Call the devices. A real home does this once the friend is in the call. */
    suspend fun callDevices() =
        withContext(thread) {
            for ((number, device) in devices) if (device.on) av.call(number, ToxAvBitRate(AUDIO_BIT_RATE), ToxAvBitRate(0))
        }

    /** Ask the devices in session for a blob. */
    suspend fun fetch(blob: BlobId) = withContext(thread) { sendAll(SessionMessage.WantBlob(blob)) }

    /** Offer a blob to the devices in session and cancel the offer at once. The devices get both in one iteration. */
    suspend fun offerGoneBlob() =
        withContext(thread) {
            for ((number, device) in devices) {
                if (!device.on) continue
                val file = tox.fileSend(number, Frame.PACKET_ID, 1, null, byteArrayOf())
                tox.fileControl(number, file, ToxFileControl.CANCEL)
            }
        }

    private fun on(event: ToxCoreEvent) {
        when (event) {
            is ToxCoreEvent.Log -> {
                platform.log(event)
            }

            is ToxCoreEvent.FriendRequest -> {
                if (event.message.decodeToString() != "pair:$code") return
                val number = tox.friendAddNorequest(event.publicKey)
                val key = PublicKey(Bytes.of(event.publicKey.toByteArray()))
                devices[number] = Device(key)
                writeHere(accountGraph, Content.Device(key, ""))
            }

            is ToxCoreEvent.FriendName -> {
                val device = devices[event.friendNumber] ?: return
                writeHere(accountGraph, Content.Device(device.key, event.name.decodeToString()))
            }

            is ToxCoreEvent.FriendConnectionStatus -> {
                val device = devices[event.friendNumber] ?: return
                if (event.connectionStatus == ToxConnection.NONE) {
                    device.on = false
                    queues.remove(event.friendNumber)
                    sessions.value = devices.values.count { it.on }
                } else {
                    send(event.friendNumber, SessionMessage.hello)
                }
            }

            is ToxCoreEvent.FriendLosslessPacket -> {
                val device = devices[event.friendNumber] ?: return
                val bytes = device.frames.push(Bytes.of(event.data)).getOrNull() ?: return
                SessionMessage.decode(bytes).getOrNull()?.let { received(event.friendNumber, device, it) }
            }

            is ToxCoreEvent.FileRecv -> {
                val blob = BlobId(Bytes.of(tox.fileGetFileId(event.friendNumber, event.fileNumber).toByteArray()))
                incoming[event.fileNumber] = blob to ByteArrayOutputStream()
                tox.fileControl(event.friendNumber, event.fileNumber, ToxFileControl.RESUME)
            }

            is ToxCoreEvent.FileRecvChunk -> {
                val (blob, bytes) = incoming[event.fileNumber] ?: return
                if (event.data.isNotEmpty()) {
                    bytes.write(event.data)
                } else {
                    incoming.remove(event.fileNumber)
                    blobs[blob] = bytes.toByteArray()
                }
            }

            is ToxCoreEvent.FileChunkRequest -> {
                val bytes = outgoing[event.fileNumber] ?: return
                if (event.length == 0L) {
                    outgoing.remove(event.fileNumber)
                    return
                }
                val end = minOf(bytes.size, (event.position + event.length).toInt())
                tox.fileSendChunk(event.friendNumber, event.fileNumber, event.position, bytes.copyOfRange(event.position.toInt(), end))
            }

            else -> {}
        }
    }

    private fun received(
        number: ToxFriendNumber,
        device: Device,
        message: SessionMessage,
    ) {
        when (message) {
            is SessionMessage.Hello -> {
                // We receive another Hello if the device reconnected before Tox
                // noticed.
                if (device.on) send(number, SessionMessage.hello)
                device.on = true
                sessions.value = devices.values.count { it.on }
                send(number, Session.summary(store))
                send(number, SessionMessage.Facts(live.all(), true))
            }

            is SessionMessage.Events -> {
                take(number, device, message.events)
            }

            is SessionMessage.WantBlob -> {
                val bytes = blobs[message.blob]
                if (bytes == null) {
                    send(number, SessionMessage.NoBlob(message.blob))
                } else {
                    val file =
                        tox.fileSend(
                            number,
                            Frame.PACKET_ID,
                            bytes.size.toLong(),
                            ToxFileId(message.blob.bytes.toByteArray()),
                            byteArrayOf(),
                        )
                    outgoing[file] = bytes
                }
            }

            is SessionMessage.Call -> {
                calls.update { it + message }
            }

            is SessionMessage.Read -> {
                reads.update { it + message.marks }
            }

            else -> {
                Session.answer(store, message).forEach { send(number, it) }
            }
        }
    }

    /** Take the events of the device once the parents are here, and ask for missing parents. */
    private fun take(
        number: ToxFriendNumber,
        device: Device,
        events: List<Bytes>,
    ) {
        var waiting =
            events.mapNotNull { bytes -> Event.decode(bytes).getOrNull()?.let { bytes to it } }.filter {
                it.second.author ==
                    device.key
            }
        while (true) {
            val ready = waiting.filter { (_, e) -> e.parents.all(store::member) }
            if (ready.isEmpty()) break
            for ((bytes, e) in ready) {
                store.insert(bytes)
                taken.update { it + e }
            }
            push(ready.map { it.first }, except = number)
            waiting = waiting - ready.toSet()
        }
        val lacking = waiting.flatMap { it.second.parents }.filter { !store.member(it) }.distinct()
        Session.want(lacking).forEach { send(number, it) }
    }

    private fun writeHere(
        graph: GraphId,
        content: Content,
    ) {
        val (_, bytes) = store.create(graph, account, now(), content)
        push(listOf(bytes))
    }

    private fun push(
        events: List<Bytes>,
        except: ToxFriendNumber? = null,
    ) {
        for ((number, device) in devices) {
            if (device.on && number != except) Session.batches(events).forEach { send(number, it) }
        }
    }

    private fun sendAll(message: SessionMessage) {
        for ((number, device) in devices) if (device.on) send(number, message)
    }

    private fun send(
        number: ToxFriendNumber,
        message: SessionMessage,
    ) {
        val queue = queues.getOrPut(number) { ArrayDeque() }
        Frame.frames(message.encode()).forEach { queue.addLast(it.toByteArray()) }
        flush()
    }

    /** Give toxcore the packets it has room for. The rest wait for the next iteration. */
    private fun flush() {
        for ((number, queue) in queues) {
            while (queue.isNotEmpty()) {
                try {
                    tox.friendSendLosslessPacket(number, queue.first())
                    queue.removeFirst()
                } catch (e: ToxFriendCustomPacketException) {
                    if (e.code != ToxFriendCustomPacketException.Code.SENDQ) queue.clear()
                    break
                }
            }
        }
    }

    private companion object {
        const val CODE_SIZE = 16
        const val AUDIO_BIT_RATE = 48
    }
}
