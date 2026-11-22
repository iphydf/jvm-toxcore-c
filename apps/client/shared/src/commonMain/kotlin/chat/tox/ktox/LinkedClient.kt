package chat.tox.ktox

import chat.tox.sync.AccountState
import chat.tox.sync.BlobId
import chat.tox.sync.Bytes
import chat.tox.sync.CallAction
import chat.tox.sync.CallState
import chat.tox.sync.ChatId
import chat.tox.sync.ChatKind
import chat.tox.sync.Connection
import chat.tox.sync.Content
import chat.tox.sync.Event
import chat.tox.sync.EventId
import chat.tox.sync.Frame
import chat.tox.sync.GraphId
import chat.tox.sync.Index
import chat.tox.sync.InviteStatus
import chat.tox.sync.Kept
import chat.tox.sync.MessageKind
import chat.tox.sync.PairingLink
import chat.tox.sync.PictureEncoding
import chat.tox.sync.Privacy
import chat.tox.sync.PublicKey
import chat.tox.sync.Replica
import chat.tox.sync.Role
import chat.tox.sync.Scope
import chat.tox.sync.Session
import chat.tox.sync.SessionMessage
import chat.tox.sync.Setting
import chat.tox.sync.Subject
import chat.tox.sync.UserStatus
import chat.tox.sync.Value
import im.tox.tox4j.core.ToxCoreEvent
import im.tox.tox4j.core.data.ToxAddress
import im.tox.tox4j.core.data.ToxFileId
import im.tox.tox4j.core.data.ToxFileNumber
import im.tox.tox4j.core.data.ToxFriendNumber
import im.tox.tox4j.core.enums.ToxConnection
import im.tox.tox4j.core.enums.ToxFileControl
import im.tox.tox4j.core.enums.ToxGroupPrivacyState
import im.tox.tox4j.core.enums.ToxGroupRole
import im.tox.tox4j.core.enums.ToxUserStatus
import im.tox.tox4j.core.exceptions.ToxFileControlException
import im.tox.tox4j.core.exceptions.ToxFileSendChunkException
import im.tox.tox4j.core.exceptions.ToxFileSendException
import im.tox.tox4j.core.exceptions.ToxFriendAddException
import im.tox.tox4j.core.exceptions.ToxFriendCustomPacketException
import im.tox.tox4j.core.options.SavedataOptions
import im.tox.tox4j.impl.jni.ToxAvImpl
import im.tox.tox4j.impl.jni.ToxCoreImpl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.Executors

/** The home of a linked profile, kept sealed in the profile directory. */
internal data class Link(
    /** The home's Tox address in hex. */
    val home: String,
    /** The pairing code, until the home accepts this device. */
    val code: String?,
    /** When we linked: messages from before then aren't new here. */
    val since: Long,
) {
    /** The key of the account. The home runs it, so it is also the key of the home. */
    val account: PublicKey get() = PublicKey(Bytes.of(home.take(PUBLIC_KEY_SIZE * 2).unhex()))

    fun write(
        dir: File,
        platform: Platform,
    ) = writeAtomically(File(dir, FILE), platform.seal(listOf(home, code.orEmpty(), "$since").joinToString("\n").encodeToByteArray()))

    companion object {
        const val FILE = "link"

        /** The link of the profile in [dir], or null if it isn't linked. */
        fun read(
            dir: File,
            platform: Platform,
        ): Link? {
            val file = File(dir, FILE)
            if (!file.exists()) return null
            val (home, code, since) = platform.unseal(file.readBytes()).decodeToString().split("\n")
            return Link(home, code.ifEmpty { null }, since.toLong())
        }

        fun of(pairing: PairingLink) = Link(pairing.address, pairing.code, now())
    }
}

/**
 * A linked profile: the account runs on another device, the home. The only friend of our own Tox is the home, and
 * we keep a replica of the account events in sync with it. The chats come from the events, and the actions of the
 * user become events for the home to carry out.
 *
 * Like [ToxClient], it runs on one thread, and the UI reads [state].
 */
class LinkedClient internal constructor(
    private val dir: File,
    override val id: ProfileId,
    private val platform: Platform,
    override val line: CallLine,
    /** Where to join the network: the built-in list, or a test's own nodes. */
    private val nodes: List<Node>,
) : Client {
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "tox").apply { isDaemon = true } }
    private val thread = executor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + thread)

    private val mutableState = MutableStateFlow(ClientState())
    override val state: StateFlow<ClientState> = mutableState.asStateFlow()

    private val calls: Calls =
        Calls(
            id,
            line,
            platform,
            post = { scope.launch { it() } },
            number = { key -> home.takeIf { calls.call?.friend == key } },
            key = { number -> calls.call?.friend?.takeIf { number == home } },
            friend = { key -> keyOf(key.hex)?.let(::friendOf) },
            changed = ::publish,
            // The home notes calls in the chats.
            ended = { _, _ -> },
            relay =
                object : CallRelay {
                    override fun connect(
                        friend: FriendKey,
                        video: Boolean,
                    ) = callAction(friend, CallAction.Connect(video))

                    override fun hangUp(friend: FriendKey) = callAction(friend, CallAction.HangUp)
                },
        )

    override val callVideo: CallVideo get() = calls.video

    /** Files and avatars, named by blob ID. */
    private val blobs = File(dir, "blobs")

    // Everything below belongs to the Tox thread.
    private lateinit var store: Store
    private lateinit var tox: ToxCoreImpl
    private lateinit var link: Link
    private lateinit var index: Index
    private lateinit var replica: Replica
    private var settings = Settings()
    private var autoAccept = DEFAULT_AUTO_ACCEPT
    private var home: ToxFriendNumber? = null
    private var connection = ToxConnection.NONE
    private var homeConnection = ToxConnection.NONE
    private var incoming = Frame.Reassembler()

    /** Packets for the home that toxcore had no room for yet. */
    private val outgoing = ArrayDeque<ByteArray>()

    /** The account, folded from its events, and the last event folded in, by rank and ID. */
    private var account = AccountState()
    private var folded: Pair<ULong, EventId>? = null

    /** When each friend request came. */
    private val requested = HashMap<PublicKey, Long>()

    /** Local data about friends and groups: drafts, nicknames and the like. */
    private var local = mapOf<FriendKey, StoredFriend>()
    private var localGroups = mapOf<GroupId, StoredGroup>()

    private var chat: Chat? = null
    private var groupChat: GroupChat? = null
    private var visible = false

    /** The last message and the number of unread ones in each friend's chat and each group. */
    private val friendSummaries = HashMap<FriendKey, Pair<Message?, Int>>()
    private val groupSummaries = HashMap<GroupId, Pair<GroupMessage?, Int>>()

    /** Blobs missing at the home in this session. */
    private val missing = HashSet<BlobId>()

    private val transfers = BlobTransfers(blobs)
    private var progressChanged = false
    private var lastProgress = 0L

    private var unsaved = false
    private var restart = false
    private var lastBootstrap = 0L

    override fun start() {
        scope.launch { run() }
    }

    override fun close() {
        runBlocking(thread) {
            scope.coroutineContext.job.cancelAndJoin()
            if (::tox.isInitialized) {
                calls.stop()
                save()
                transfers.stopAll()
                tox.close()
            }
            if (::store.isInitialized) store.close()
        }
        executor.shutdown()
    }

    private suspend fun run() {
        dir.mkdirs()
        blobs.mkdirs()
        try {
            store = Store(File(dir, "chats.db").path, platform::openDatabase)
            link = Link.read(dir, platform) ?: error("not a linked profile: $dir")
        } catch (e: StorageLocked) {
            mutableState.value = ClientState(problem = e.message)
            return
        }
        settings = store.settings()
        autoAccept = store.autoAccept()
        local = store.friends()
        localGroups = store.groups()
        index = store.eventIndex()
        refold()
        while (true) {
            open()
            while (!restart) {
                tox.iterate().forEach(::on)
                calls.iterate()
                flush()
                if (connection == ToxConnection.NONE && System.currentTimeMillis() - lastBootstrap >= BOOTSTRAP_INTERVAL_MS) {
                    lastBootstrap = System.currentTimeMillis()
                    bootstrap(tox, settings, nodes)
                }
                if (unsaved) save()
                if (progressChanged && System.currentTimeMillis() - lastProgress >= PROGRESS_INTERVAL_MS) publish()
                val wait = minOf(tox.iterationInterval, calls.iterationInterval).toLong()
                if (wait > 0) delay(wait) else yield()
            }
            calls.stop()
            save()
            transfers.stopAll()
            tox.close()
            restart = false
        }
    }

    private fun open() {
        val profileFile = File(dir, PROFILE)
        val savedata = if (profileFile.exists()) SavedataOptions.ToxSave(platform.unseal(profileFile.readBytes())) else SavedataOptions.None
        tox = ToxCoreImpl(toxOptions(settings, savedata))
        transfers.tox = tox
        home = tox.friendList.firstOrNull()
        if (home == null) {
            // The friend request with the pairing code. The home accepts it once.
            val code = link.code ?: error("a linked profile without its home")
            home = tox.friendAdd(ToxAddress(link.home.unhex()), "pair:$code".encodeToByteArray())
        }
        // The home lists this device by this name.
        tox.setName(deviceLabel(platform).encodeToByteArray())
        save()
        calls.start(ToxAvImpl(tox))
        replica = Replica(PublicKey(Bytes.of(tox.publicKey.toByteArray())), link.account, index)
        incoming = Frame.Reassembler()
        outgoing.clear()
        connection = ToxConnection.NONE
        homeConnection = ToxConnection.NONE
        lastBootstrap = 0
        summarize()
        publish()
    }

    private fun save() {
        writeAtomically(File(dir, PROFILE), platform.seal(tox.savedata))
        unsaved = false
    }

    /** This client as a node on this machine, for other clients to bootstrap from. */
    internal suspend fun localNode(): Node =
        withContext(thread) { Node("127.0.0.1", tox.udpPort.value, emptyList(), tox.dhtId.toByteArray().hex()) }

    private fun on(event: ToxCoreEvent) {
        when (event) {
            is ToxCoreEvent.SelfConnectionStatus -> {
                connection = event.connectionStatus
                publish()
            }

            is ToxCoreEvent.FriendConnectionStatus -> {
                if (event.friendNumber == home) homeConnected(event.connectionStatus)
            }

            is ToxCoreEvent.FriendLosslessPacket -> {
                if (event.friendNumber == home) received(event.data)
            }

            is ToxCoreEvent.FileRecv -> {
                if (event.friendNumber != home || !transfers.offered(event.friendNumber, event.fileNumber, event.kind, event.fileSize)) {
                    runCatching { tox.fileControl(event.friendNumber, event.fileNumber, ToxFileControl.CANCEL) }
                }
            }

            is ToxCoreEvent.FileRecvChunk -> {
                event.handle()
            }

            is ToxCoreEvent.FileRecvControl -> {
                if (event.control == ToxFileControl.CANCEL) transfers.cancelled(event.friendNumber, event.fileNumber)
            }

            is ToxCoreEvent.FileChunkRequest -> {
                transfers.request(event.friendNumber, event.fileNumber, event.position, event.length.toInt())
            }

            else -> {}
        }
    }

    // The session with the home.

    private fun homeConnected(status: ToxConnection) {
        val was = homeConnection
        homeConnection = status
        if (status != ToxConnection.NONE && was == ToxConnection.NONE) {
            sendToHome(listOf(SessionMessage.hello))
        } else if (status == ToxConnection.NONE) {
            calls.call?.let { calls.friendGone(it.friend) }
            replica.offline()
            incoming = Frame.Reassembler()
            outgoing.clear()
            missing.clear()
            transfers.stopAll()
            publish()
        }
    }

    private fun received(packet: ByteArray) {
        val bytes = incoming.push(Bytes.of(packet)).getOrNull() ?: return
        val message = SessionMessage.decode(bytes).getOrNull() ?: return
        val read = if (replica.inSession) Session.reading(message) else null
        when {
            message is SessionMessage.WantBlob -> {
                serve(message.blob)
            }

            message is SessionMessage.NoBlob -> {
                home?.let { transfers.notThere(it, message.blob) }
                missing.add(message.blob)
                refreshChats()
            }

            read != null -> {
                sendToHome(store.answer(read))
            }

            else -> {
                sendToHome(replica.received(message))
                if (message is SessionMessage.Hello && replica.inSession) {
                    if (link.code != null) {
                        link = link.copy(code = null)
                        link.write(dir, platform)
                    }
                    fetchBlobs()
                }
                took()
                // Live facts change no events.
                if (message is SessionMessage.Facts) {
                    ringing()
                    publish()
                }
            }
        }
    }

    private fun sendToHome(messages: List<SessionMessage>) {
        for (message in messages) Frame.frames(message.encode()).forEach { outgoing.addLast(it.toByteArray()) }
        flush()
    }

    /** Hands toxcore the packets it has room for. The rest wait for the next turn. */
    private fun flush() {
        val number = home ?: return
        while (outgoing.isNotEmpty()) {
            try {
                tox.friendSendLosslessPacket(number, outgoing.first())
                outgoing.removeFirst()
            } catch (e: ToxFriendCustomPacketException) {
                // The session starts again when the home comes back.
                if (e.code != ToxFriendCustomPacketException.Code.SENDQ) outgoing.clear()
                return
            }
        }
    }

    /** A new event by this device, sent to the home if it's in session. */
    private fun author(
        graph: GraphId,
        content: Content,
    ) {
        val (_, _, messages) = replica.author(graph, now(), content)
        took()
        sendToHome(messages)
    }

    private val accountGraph get() = GraphId.account(link.account)

    private fun friendGraph(friend: PublicKey) = GraphId.friend(link.account, friend)

    /** Stores the new events and updates the state with them. */
    private fun took() {
        val added = index.added()
        index.withoutAdded()
        if (added.isEmpty()) return
        store.addEvents(added)
        val mine = added.filter { it.second.graph == accountGraph }.sortedWith(compareBy({ it.second.rank }, { it.first }))
        val top = folded
        if (top == null || mine.all { compareValuesBy(it.second.rank to it.first, top, { p -> p.first }, { p -> p.second }) > 0 }) {
            mine.forEach { (i, e, _) -> fold(i, e) }
        } else {
            refold()
        }
        val graphs = added.map { it.second.graph }.toSet()
        if (mine.isNotEmpty()) summarize() else summarize(graphs)
        notify(added)
        refreshChats(graphs)
        fetchBlobs(added.map { it.first })
        readToEnd()
        publish()
    }

    private fun refold() {
        account = AccountState()
        requested.clear()
        folded = null
        for (e in store.eventsByRank(accountGraph)) fold(e.id, e.event)
    }

    private fun fold(
        i: EventId,
        e: Event,
    ) {
        account.apply(i, e.content)
        val content = e.content
        if (content is Content.FriendRequest) requested[content.pk] = e.time
        folded = e.rank to i
    }

    // Account state.

    private fun kept(subject: Subject) = account.facts.of(subject)

    private fun live(subject: Subject) = replica.live.of(subject)

    private fun connected(pk: PublicKey) =
        (live(Subject.Friend(pk)).first<Value.ConnectionValue>()?.connection ?: Connection.NONE) != Connection.NONE

    private inline fun <reified T : Value> List<Value>.first(): T? = filterIsInstance<T>().firstOrNull()

    /** The friends of the account for the UI, without the devices of the account and without us. */
    private fun friendKeys(): List<PublicKey> = account.friendKeys(link.account, replica.device)

    private fun chatOf(group: GroupId): ChatId? = account.joinedChats.firstOrNull { idOf(it) == group }

    private fun graphOf(group: GroupId) = chatOf(group)?.let(GraphId::chat)

    private fun setting(
        graph: GraphId,
        kind: ULong,
    ): Kept? = account.settings[Scope.Conversation(graph)]?.get(kind)

    private fun muteOf(graph: GraphId): Mute? =
        (setting(graph, MUTE_KIND)?.value as? Setting.Mute)?.let { Mute(it.until?.toLong(), it.mentions) }

    private fun picturesAsQoi(graph: GraphId) =
        (setting(graph, PICTURES_KIND)?.value as? Setting.PictureFormat)?.format == PictureEncoding.QOI

    /** The rank of the last event read in [graph], or -1. */
    private fun readRank(graph: GraphId): Long = account.read[graph]?.first?.toLong() ?: -1

    /** Our name for messages: the self name of the chat if there is one, else the name of the account. */
    private fun sender(chat: ChatId?): String =
        chat?.let { kept(Subject.Chat(it)).first<Value.SelfName>()?.name }
            ?: kept(Subject.Account).first<Value.Name>()?.name.orEmpty()

    private fun blobFile(blob: BlobId) = File(blobs, blob.bytes.hex())

    private fun here(blob: BlobId) = blobFile(blob).exists()

    private fun picture(blob: BlobId?): Picture? = blob?.takeIf(::here)?.let { Picture(blobFile(it), it.bytes.hex()) }

    private fun avatarOf(subject: Subject) = picture(kept(subject).first<Value.Avatar>()?.blob)

    // Messages from events.

    /** The home's reason, if it refused the event that [about] refers to. */
    private fun refusal(about: List<StoredEvent>) =
        about
            .map { it.event.content }
            .filterIsInstance<Content.Refused>()
            .lastOrNull()
            ?.reason

    private fun messagesOf(
        friend: FriendKey,
        events: List<StoredEvent>,
    ): List<Message> {
        val about = store.eventsAbout(events.map { it.id }).groupBy { it.event.content.refersTo }
        return events.mapNotNull { message(friend, it, about[it.id].orEmpty()) }
    }

    private fun message(
        friend: FriendKey,
        e: StoredEvent,
        about: List<StoredEvent>,
    ): Message? {
        val id = MessageId(e.row)
        val time = e.event.time
        return when (val c = e.event.content) {
            is Content.Received -> {
                Message(id, friend, false, c.kind == MessageKind.ACTION, c.message.toByteArray().decode(), time, true)
            }

            is Content.Send -> {
                val delivered = about.any { it.event.content is Content.Delivered }
                Message(
                    id,
                    friend,
                    true,
                    c.kind == MessageKind.ACTION,
                    c.message.toByteArray().decode(),
                    time,
                    delivered,
                    refused = refusal(about),
                    sent = about.any { it.event.content is Content.Sent },
                )
            }

            is Content.CallStarted -> {
                // Calls show up once they end, because the outcome is part of the message.
                val ended = about.map { it.event.content }.filterIsInstance<Content.CallEnded>().lastOrNull() ?: return null
                val outcome =
                    when {
                        ended.duration != null -> CallOutcome.ANSWERED
                        ended.declined -> CallOutcome.DECLINED
                        else -> CallOutcome.MISSED
                    }
                val note = CallNote(c.video, outcome, (ended.duration?.toLong() ?: 0) / MILLIS)
                Message(id, friend, !c.incoming, false, "", time, true, call = note)
            }

            is Content.File -> {
                Message(id, friend, !c.incoming, false, "", time, true, file = fileOf(c, about), refused = refusal(about))
            }

            else -> {
                null
            }
        }
    }

    /** The state of a file of the account, from the events about it and the blobs on this device. */
    private fun fileOf(
        c: Content.File,
        about: List<StoredEvent>,
    ): FileTransfer {
        val contents = about.sortedWith(compareBy({ it.event.rank }, { it.id })).map { it.event.content }
        val ended = contents.filterIsInstance<Content.FileEnded>().lastOrNull()
        val answered = contents.filterIsInstance<Content.FileAnswered>().lastOrNull()
        val refused = contents.any { it is Content.Refused }
        val blob = ended?.blob ?: c.blob
        val fetch = blob?.let(transfers::progress)
        // Our own file is here from the start, so only the end of sending makes it done.
        val state =
            when {
                refused || (!c.incoming && ended?.ok == false) -> FileState.CANCELLED
                !c.incoming -> if (ended != null) FileState.DONE else FileState.ACTIVE
                blob != null && here(blob) -> FileState.DONE
                ended?.ok == false || answered?.accepted == false -> FileState.CANCELLED
                fetch != null -> FileState.ACTIVE
                blob != null && blob in missing -> FileState.CANCELLED
                ended != null -> FileState.OFFERED
                answered?.accepted == true -> FileState.ACTIVE
                else -> FileState.OFFERED
            }
        val done =
            when {
                state == FileState.DONE -> c.size.toLong()
                fetch != null -> fetch
                else -> 0
            }
        return FileTransfer(c.name, c.size.toLong(), state, done, blob?.let(::blobFile) ?: File(blobs, "none"))
    }

    private fun groupMessagesOf(
        group: GroupId,
        chat: ChatId,
        events: List<StoredEvent>,
    ): List<GroupMessage> {
        val about = store.eventsAbout(events.map { it.id }).groupBy { it.event.content.refersTo }
        val self =
            kept(Subject.Chat(chat))
                .first<Value.SelfKey>()
                ?.pk
                ?.let(::hexOf)
                .orEmpty()
        val ignored = localGroups[group]?.ignored.orEmpty()
        return events.mapNotNull { e ->
            val id = MessageId(e.row)
            val time = e.event.time
            val sent = about[e.id].orEmpty().any { it.event.content is Content.Sent }
            when (val c = e.event.content) {
                is Content.Received -> {
                    val from = c.from?.let(::hexOf).orEmpty()
                    if (from in ignored) return@mapNotNull null
                    GroupMessage(
                        id,
                        group,
                        from,
                        c.sender,
                        false,
                        c.kind == MessageKind.ACTION,
                        false,
                        c.message.toByteArray().decode(),
                        time,
                        true,
                    )
                }

                is Content.Send -> {
                    GroupMessage(
                        id,
                        group,
                        self,
                        c.sender,
                        true,
                        c.kind == MessageKind.ACTION,
                        false,
                        c.message.toByteArray().decode(),
                        time,
                        sent,
                        refused = refusal(about[e.id].orEmpty()),
                    )
                }

                is Content.ReceivedPrivately -> {
                    val from = hexOf(c.from)
                    if (from in ignored) return@mapNotNull null
                    GroupMessage(
                        id,
                        group,
                        from,
                        c.sender,
                        false,
                        c.kind == MessageKind.ACTION,
                        true,
                        c.message.toByteArray().decode(),
                        time,
                        true,
                    )
                }

                is Content.SendPrivately -> {
                    val to = Recipient(hexOf(c.to), peerName(chat, c.to))
                    GroupMessage(
                        id,
                        group,
                        self,
                        c.sender,
                        true,
                        c.kind == MessageKind.ACTION,
                        true,
                        c.message.toByteArray().decode(),
                        time,
                        sent,
                        to,
                        refused = refusal(about[e.id].orEmpty()),
                    )
                }

                is Content.File -> {
                    val from = if (c.incoming) "" else self
                    GroupMessage(
                        id,
                        group,
                        from,
                        c.sender,
                        !c.incoming,
                        false,
                        false,
                        "",
                        time,
                        true,
                        file = fileOf(c, about[e.id].orEmpty()),
                        refused = refusal(about[e.id].orEmpty()),
                    )
                }

                else -> {
                    null
                }
            }
        }
    }

    private fun peerName(
        chat: ChatId,
        pk: PublicKey,
    ) = live(Subject.Peer(chat, pk)).first<Value.Name>()?.name.orEmpty()

    /** Up to [limit] messages of a friend's chat before [before] (or the newest), oldest first. */
    private fun friendPage(
        friend: FriendKey,
        before: StoredEvent?,
        limit: Int,
    ): Pair<List<Message>, StoredEvent?> {
        val pk = keyOf(friend.hex) ?: return emptyList<Message>() to null
        val events = store.shownEvents(friendGraph(pk), FRIEND_SHOWN, before, limit)
        return messagesOf(friend, events).asReversed() to events.lastOrNull()
    }

    private fun groupPage(
        group: GroupId,
        before: StoredEvent?,
        limit: Int,
    ): Pair<List<GroupMessage>, StoredEvent?> {
        val chat = chatOf(group) ?: return emptyList<GroupMessage>() to null
        val events = store.shownEvents(GraphId.chat(chat), GROUP_SHOWN, before, limit)
        return groupMessagesOf(group, chat, events).asReversed() to events.lastOrNull()
    }

    /** The oldest events in the open chats. Older pages start there. */
    private var chatOldest: StoredEvent? = null
    private var groupOldest: StoredEvent? = null

    /** Whether the open chats wait for an older page from the home, to show it when it comes. */
    private var chatWaiting = false
    private var groupWaiting = false

    /** Reload the open chats from the store if their graph is in [graphs]. The number of messages stays or grows. */
    private fun refreshChats(graphs: Set<GraphId>? = null) {
        chat?.let { open ->
            val pk = keyOf(open.friend.hex) ?: return@let
            if (graphs != null && friendGraph(pk) !in graphs) return@let
            val (messages, oldest) = friendPage(open.friend, null, maxOf(PAGE, open.messages.size) + if (chatWaiting) PAGE else 0)
            // Until the page shows.
            if (oldest?.id != chatOldest?.id) chatWaiting = false
            chat = open.copy(messages = messages, hasOlder = hasOlder(friendGraph(pk), FRIEND_SHOWN, oldest))
            chatOldest = oldest
        }
        groupChat?.let { open ->
            val graph = graphOf(open.group) ?: return@let
            if (graphs != null && graph !in graphs) return@let
            val (messages, oldest) = groupPage(open.group, null, maxOf(PAGE, open.messages.size) + if (groupWaiting) PAGE else 0)
            if (oldest?.id != groupOldest?.id) groupWaiting = false
            groupChat = open.copy(messages = messages, hasOlder = hasOlder(graph, GROUP_SHOWN, oldest))
            groupOldest = oldest
        }
    }

    /** Whether there's more before [oldest] in a chat: here, or at the home. */
    private fun hasOlder(
        graph: GraphId,
        kinds: Set<ULong>,
        oldest: StoredEvent?,
    ) = (oldest != null && store.shownEvents(graph, kinds, oldest, 1).isNotEmpty()) || index.frontier(graph).isNotEmpty()

    // The chat list.

    /** Works out the last message and unread count of the chats of [graphs], or of all. */
    private fun summarize(graphs: Set<GraphId>? = null) {
        for (pk in friendKeys()) {
            val graph = friendGraph(pk)
            if (graphs != null && graph !in graphs) continue
            val friend = FriendKey(hexOf(pk))
            val last = friendPage(friend, null, 1).first.lastOrNull()
            friendSummaries[friend] = last to unread(graph)
        }
        for (chat in account.joinedChats) {
            val graph = GraphId.chat(chat)
            if (graphs != null && graph !in graphs) continue
            val group = idOf(chat)
            groupSummaries[group] = groupPage(group, null, 1).first.lastOrNull() to unread(graph)
        }
    }

    /** Messages to us since the last one read, and since we linked: earlier ones were for the other devices. */
    private fun unread(graph: GraphId): Int {
        val theirs = store.eventsAbove(graph, THEIRS, readRank(graph), link.since)
        val about =
            store
                .eventsAbout(
                    theirs.filter { it.event.content is Content.CallStarted }.map { it.id },
                ).groupBy { it.event.content.refersTo }
        return theirs.count { e ->
            when (val c = e.event.content) {
                is Content.File -> {
                    c.incoming
                }

                // Only missed calls.
                is Content.CallStarted -> {
                    c.incoming &&
                        about[e.id].orEmpty().any {
                            (it.event.content as? Content.CallEnded)?.let { end -> end.duration == null && !end.declined } ==
                                true
                        }
                }

                else -> {
                    true
                }
            }
        }
    }

    /** Notify the user of new messages as the mute setting allows, except in the chat on screen and for read ones. */
    private fun notify(added: List<Triple<EventId, Event, Bytes>>) {
        val fresh = added.filter { (_, e, _) -> e.time >= link.since && e.rank.toLong() > readRank(e.graph) && e.author != replica.device }
        if (fresh.isEmpty()) return
        val friends = friendKeys().associateBy { friendGraph(it) }
        val chats = account.joinedChats.associateBy { GraphId.chat(it) }
        val stored = store.events(fresh.map { it.first }).associateBy { it.id }
        for ((i, e, _) in fresh) {
            val event = stored[i] ?: continue
            val pk = friends[e.graph]
            val c = e.content
            if (pk != null && (c is Content.Received || (c is Content.File && c.incoming))) {
                val key = FriendKey(hexOf(pk))
                if (visible && chat?.friend == key) continue
                val message = message(key, event, emptyList()) ?: continue
                if (!muteOf(e.graph).on(now())) platform.notifyMessage(id, friendOf(pk), message)
            }
            val chat = chats[e.graph] ?: continue
            if (c !is Content.Received && c !is Content.ReceivedPrivately) continue
            val group = idOf(chat)
            if (visible && groupChat?.group == group) continue
            val message = groupMessagesOf(group, chat, listOf(event)).firstOrNull() ?: continue
            val shown = groupOf(chat)
            val name = kept(Subject.Account).first<Value.Name>()?.name.orEmpty()
            val mentioned = message.private || (name.isNotBlank() && message.text.contains(name, ignoreCase = true))
            val mute = muteOf(e.graph)
            if (!mute.on(now()) || (mute?.mentions == true && mentioned)) platform.notifyGroupMessage(id, shown, message)
        }
    }

    /** Mark the open chat read up to the newest event if the user sees the chat and the read mark is older. */
    private fun readToEnd() {
        if (!visible) return
        val graph =
            chat?.let { keyOf(it.friend.hex)?.let(::friendGraph) }
                ?: groupChat?.let { graphOf(it.group) }
                ?: return
        val newest =
            index.headsOf(graph).mapNotNull { i -> index.rankOf(i)?.let { it to i } }.maxWithOrNull(compareBy({ it.first }, { it.second }))
                ?: return
        val read = account.read[graph]
        if (read != null && compareValuesBy(newest, read, { it.first }, { it.second }) <= 0) return
        author(accountGraph, Content.ReadUpTo(graph, newest.second, newest.first))
    }

    private fun publish() {
        val live = replica.inSession
        val accountFacts = kept(Subject.Account)
        val profile =
            Profile(
                address =
                    accountFacts
                        .first<Value.Address>()
                        ?.address
                        ?.toByteArray()
                        ?.hex() ?: link.home.uppercase(),
                name = accountFacts.first<Value.Name>()?.name.orEmpty(),
                statusMessage = accountFacts.first<Value.StatusMessage>()?.message.orEmpty(),
                status = accountFacts.first<Value.Status>()?.status?.let(::toxStatus) ?: ToxUserStatus.NONE,
                connection =
                    if (live) {
                        live(Subject.Account).first<Value.ConnectionValue>()?.connection?.let(::toxConnection)
                            ?: ToxConnection.TCP
                    } else {
                        ToxConnection.NONE
                    },
                avatar = avatarOf(Subject.Account),
            )
        val friends = friendKeys().map(::friendOf)
        val requests =
            account.friends
                .filter { (_, f) -> !f.wanted && f.request != null }
                .map { (pk, f) -> FriendRequest(FriendKey(hexOf(pk)), f.request.orEmpty(), requested[pk] ?: 0) }
        val groups = account.joinedChats.map(::groupOf)
        val invites =
            account.invites
                .filter { (_, v) -> v.status == InviteStatus.Pending }
                .map { (i, v) ->
                    GroupInvite(
                        FriendKey(hexOf(v.from)),
                        v.name,
                        i.bytes.toByteArray().hex(),
                        0,
                        if (v.kind == ChatKind.GROUP) GroupKind.GROUP else GroupKind.CONFERENCE,
                    )
                }
        mutableState.value =
            ClientState(
                profile = profile,
                friends = friends.sortedWith(compareByDescending<Friend> { it.last?.time ?: 0L }.thenBy { it.displayName }),
                requests = requests,
                settings = settings,
                autoAccept = autoAccept,
                chat = chat,
                progress = progress(),
                groups = groups,
                invites = invites,
                groupChat = groupChat,
                call = calls.call,
                linked =
                    Linked(
                        home = link.home.uppercase(),
                        paired = link.code == null,
                        connected = live,
                    ),
                devices =
                    account.devices.map { (pk, name) ->
                        Device(
                            hexOf(pk),
                            name,
                            self = pk == replica.device,
                            home = pk == link.account,
                            online =
                                when (pk) {
                                    link.account -> live

                                    replica.device -> true

                                    // The home tells us about the others while we're in session.
                                    else -> connected(pk).takeIf { live }
                                },
                        )
                    },
                loaded = true,
            )
        progressChanged = false
        lastProgress = System.currentTimeMillis()
    }

    /** Progress of blob downloads for the file messages in the open chat. */
    private fun progress(): Map<MessageId, Long> {
        val open = chat ?: return emptyMap()
        return open.messages
            .mapNotNull { m ->
                val blob =
                    m.file
                        ?.file
                        ?.name
                        ?.let(Bytes::fromHex)
                        ?.let(::BlobId) ?: return@mapNotNull null
                transfers.progress(blob)?.let { m.id to it }
            }.toMap()
    }

    private fun friendOf(pk: PublicKey): Friend {
        val key = FriendKey(hexOf(pk))
        val subject = Subject.Friend(pk)
        val (last, unread) = friendSummaries[key] ?: (null to 0)
        val mine = local[key] ?: StoredFriend("", "", 0)
        val graph = friendGraph(pk)
        return Friend(
            key = key,
            name = kept(subject).first<Value.Name>()?.name.orEmpty(),
            statusMessage = kept(subject).first<Value.StatusMessage>()?.message.orEmpty(),
            status = live(subject).first<Value.Status>()?.status?.let(::toxStatus) ?: ToxUserStatus.NONE,
            connection = live(subject).first<Value.ConnectionValue>()?.connection?.let(::toxConnection) ?: ToxConnection.NONE,
            typing = live(subject).first<Value.Typing>()?.typing == true,
            unread = unread,
            last = last,
            avatar = avatarOf(subject),
            mute = muteOf(graph),
            draft = mine.draft,
            nickname = mine.nickname,
            hideAfterZero = mine.hideAfterZero,
            picturesAsQoi = picturesAsQoi(graph),
        )
    }

    private fun groupOf(chat: ChatId): Group {
        val id = idOf(chat)
        val subject = Subject.Chat(chat)
        val facts = kept(subject)
        val graph = GraphId.chat(chat)
        val self = facts.first<Value.SelfKey>()?.pk
        val peers =
            replica.live
                .all()
                .mapNotNull { (s, v) -> (s as? Subject.Peer)?.takeIf { it.chat == chat && v == Value.Present(true) }?.pk }
                .distinct()
                .map { pk ->
                    val peer = live(Subject.Peer(chat, pk))
                    Peer(
                        key = hexOf(pk),
                        name = peer.first<Value.Name>()?.name.orEmpty(),
                        role = peer.first<Value.RoleValue>()?.role?.let(::toxRole) ?: ToxGroupRole.USER,
                        status = peer.first<Value.Status>()?.status?.let(::toxStatus) ?: ToxUserStatus.NONE,
                        self = pk == self,
                    )
                }.sortedBy { it.role.ordinal }
        val (last, unread) = groupSummaries[id] ?: (null to 0)
        val mine = localGroups[id]
        return Group(
            id = id,
            name = facts.first<Value.Name>()?.name.orEmpty(),
            topic = facts.first<Value.Topic>()?.topic.orEmpty(),
            privacy =
                if (facts.first<Value.PrivacyValue>()?.privacy ==
                    Privacy.PRIVATE
                ) {
                    ToxGroupPrivacyState.PRIVATE
                } else {
                    ToxGroupPrivacyState.PUBLIC
                },
            connected = replica.inSession,
            peers = peers,
            selfRole = facts.first<Value.RoleValue>()?.role?.let(::toxRole) ?: ToxGroupRole.USER,
            password = facts.first<Value.Password>()?.password.orEmpty(),
            peerLimit = facts.first<Value.PeerLimit>()?.limit?.toInt() ?: 0,
            topicLocked = facts.first<Value.TopicLock>()?.locked == true,
            unread = unread,
            last = last,
            problem = null,
            mute = muteOf(graph),
            draft = mine?.draft ?: Draft(),
            kind = if (chat is ChatId.Group) GroupKind.GROUP else GroupKind.CONFERENCE,
            relayBot = account.relayBots[chat]?.let(::hexOf),
            ignored = mine?.ignored.orEmpty(),
        )
    }

    // Calls.

    private fun callAction(
        friend: FriendKey,
        action: CallAction,
    ) {
        keyOf(friend.hex)?.let { sendToHome(listOf(SessionMessage.Call(it, action))) }
    }

    /** Rings while a friend's call rings at the home, until a device answers it. */
    private fun ringing() {
        val rings =
            friendKeys().mapNotNull { pk ->
                (live(Subject.Friend(pk)).first<Value.Call>()?.state as? CallState.Ringing)?.let { FriendKey(hexOf(pk)) to it.video }
            }
        val current = calls.call
        when {
            current == null -> rings.firstOrNull()?.let { (friend, video) -> calls.ring(friend, video) }
            rings.none { it.first == current.friend } -> calls.stoppedRinging(current.friend)
        }
    }

    // Blobs: files and avatars, which move as Tox file transfers between us and the home.

    /**
     * Asks the home for the blobs we show and don't have: avatars, and files up to the auto-accept size. Those are
     * the files of [added] events, the last ones of the chats, and the ones the open chat shows.
     */
    private fun fetchBlobs(added: List<EventId> = emptyList()) {
        if (!replica.inSession) return
        val avatars =
            (listOf<Subject>(Subject.Account) + friendKeys().map { Subject.Friend(it) })
                .mapNotNull { kept(it).first<Value.Avatar>()?.blob }
        avatars.forEach(::fetch)
        val shown = chat?.messages.orEmpty() + friendSummaries.values.mapNotNull { it.first }
        val files =
            store.events(added).flatMap { e ->
                listOfNotNull(
                    e.event.content.refersTo
                        ?.takeIf { e.event.content is Content.FileEnded },
                    e.id,
                )
            }
        val rows = shown.filter { it.file?.state == FileState.OFFERED }.map { it.id.value }.toSet()
        val offered = (store.events(files) + rows.mapNotNull(store::eventAt)).distinctBy { it.id }
        for (e in offered) {
            val c = e.event.content as? Content.File ?: continue
            if (c.size.toLong() <= autoAccept) blobOf(e)?.let(::fetch)
        }
        val friendChats = friendKeys().map(::friendGraph).toSet()
        for (e in store.autoAccepted(offered, friendChats, autoAccept)) author(e.event.graph, Content.FileAnswered(e.id, true))
    }

    /** The blob a file event names, once it has one to fetch. */
    private fun blobOf(e: StoredEvent): BlobId? {
        val c = e.event.content as? Content.File ?: return null
        val ended =
            store
                .eventsAbout(listOf(e.id))
                .map { it.event.content }
                .filterIsInstance<Content.FileEnded>()
                .lastOrNull()
        return if (ended?.ok == true) ended.blob ?: c.blob else c.blob.takeIf { !c.incoming }
    }

    private fun fetch(blob: BlobId) {
        val number = home ?: return
        if (blob in missing || !replica.inSession) return
        if (transfers.want(number, blob)) sendToHome(listOf(SessionMessage.WantBlob(blob)))
    }

    private fun ToxCoreEvent.FileRecvChunk.handle() {
        val (blob, ok) =
            transfers.chunk(friendNumber, fileNumber, position, data) ?: run {
                if (transfers.isChunk(friendNumber, fileNumber)) progressChanged = true
                return
            }
        if (!ok) missing.add(blob)
        summarize()
        refreshChats()
        publish()
    }

    /** Send a blob to the home on request, or NoBlob if it isn't here. */
    private fun serve(blob: BlobId) {
        val number = home ?: return
        val file = blobFile(blob)
        if (!file.exists() || !transfers.serve(number, blob, file)) sendToHome(listOf(SessionMessage.NoBlob(blob)))
    }

    /** Move [file] into the blobs directory, named by the SHA-256 hash. */
    private fun keep(file: File): BlobId {
        val blob = BlobId(sha256(file))
        val kept = blobFile(blob)
        if (kept.exists()) file.delete() else file.renameTo(kept)
        return blob
    }

    // User actions.

    private fun on(block: () -> Unit) {
        scope.launch { block() }
    }

    override fun sendFile(
        friend: FriendKey,
        picked: PickedFile,
        picture: Boolean,
    ) {
        scope.launch(Dispatchers.IO) {
            val pk = keyOf(friend.hex) ?: return@launch
            val qoi = picture && withContext(thread) { picturesAsQoi(friendGraph(pk)) }
            val copy = File(blobs, "${randomHex(DIR_ID)}.new")
            picked.open().use { input -> copy.outputStream().use { input.copyTo(it) } }
            var name = safeName(picked.name)
            val pixels = if (qoi && !name.lowercase().endsWith(".qoi")) platform.pixels(copy) else null
            if (pixels != null) {
                copy.writeBytes(Qoi.encode(pixels))
                name = "${name.substringBeforeLast('.')}.qoi"
            }
            val size = copy.length()
            val blob = keep(copy)
            withContext(thread) {
                author(friendGraph(pk), Content.File(sender(null), null, name, size.toULong(), false, blob))
            }
        }
    }

    /** A group file goes as a blob for the home to share, to a home that says when it can't. */
    override fun sendGroupFile(
        group: GroupId,
        picked: PickedFile,
    ) {
        scope.launch(Dispatchers.IO) {
            val copy = File(blobs, "${randomHex(DIR_ID)}.new")
            picked.open().use { input -> copy.outputStream().use { input.copyTo(it) } }
            val size = copy.length()
            val blob = keep(copy)
            withContext(thread) {
                val chat = chatOf(group) ?: return@withContext
                if (!SessionMessage.refuses(replica.features)) return@withContext
                author(GraphId.chat(chat), Content.File(sender(chat), null, safeName(picked.name), size.toULong(), false, blob))
            }
        }
    }

    override fun acceptGroupFile(message: GroupMessage) = acceptEvent(message.id)

    // Only the home fetches group files from the members.
    override fun cancelGroupFile(message: GroupMessage) {}

    override fun acceptFile(message: Message) = acceptEvent(message.id)

    private fun acceptEvent(id: MessageId) =
        on {
            val e = store.eventAt(id.value) ?: return@on
            val c = e.event.content as? Content.File ?: return@on
            val ended =
                store
                    .eventsAbout(listOf(e.id))
                    .map { it.event.content }
                    .filterIsInstance<Content.FileEnded>()
                    .lastOrNull()
            when {
                ended?.ok == true -> {
                    (ended.blob ?: c.blob)?.let {
                        missing.remove(it)
                        fetch(it)
                    }
                }

                // First the home takes the file from the friend. Answers go in friend chats only: elsewhere the home
                // drops them and every later event.
                ended == null && c.incoming && friendKeys().any { friendGraph(it) == e.event.graph } -> {
                    author(e.event.graph, Content.FileAnswered(e.id, true))
                }
            }
            refreshChats()
            publish()
        }

    override fun pauseFile(message: Message) {}

    override fun resumeFile(message: Message) {}

    override fun cancelFile(message: Message) =
        on {
            val e = store.eventAt(message.id.value) ?: return@on
            // Only the home can stop a file that goes out.
            if ((e.event.content as? Content.File)?.incoming != true) return@on
            if (store.eventsAbout(listOf(e.id)).none { it.event.content is Content.FileEnded }) {
                author(e.event.graph, Content.FileAnswered(e.id, false))
            }
        }

    override suspend fun setAvatar(image: ByteArray?): Boolean {
        val png = image?.let { withContext(Dispatchers.IO) { platform.avatarPng(it, AVATAR_PIXELS) } ?: return false }
        withContext(thread) {
            val blob =
                png?.let {
                    val file = File(blobs, "${randomHex(DIR_ID)}.new")
                    file.writeBytes(it)
                    keep(file)
                }
            wish(Subject.Account, Value.Avatar(blob))
        }
        return true
    }

    private fun wish(
        subject: Subject,
        value: Value,
    ) = author(accountGraph, Content.Wish(subject, value))

    override suspend fun createGroup(
        name: String,
        private: Boolean,
    ): String? =
        withContext(thread) {
            author(accountGraph, Content.NewChat(ChatKind.GROUP, name.trim(), if (private) Privacy.PRIVATE else Privacy.PUBLIC))
            null
        }

    override suspend fun exportSave(password: String): ByteArray = error("a linked profile's account is on its home")

    override suspend fun createConference(name: String): String? =
        withContext(thread) {
            author(accountGraph, Content.NewChat(ChatKind.CONFERENCE, name.trim(), Privacy.PUBLIC))
            null
        }

    override suspend fun joinGroup(
        chatId: String,
        password: String,
    ): String? =
        withContext(thread) {
            val bytes = chatId.trim().unhexOrNull()
            if (bytes == null || bytes.size != PUBLIC_KEY_SIZE) return@withContext "A chat ID is ${PUBLIC_KEY_SIZE * 2} hex digits."
            if (GroupId(bytes.hex()) in account.joinedChats.map(::idOf)) return@withContext "You're in this group already."
            author(accountGraph, Content.JoinChat(Bytes.of(bytes), password.ifEmpty { null }))
            null
        }

    override fun acceptInvite(invite: GroupInvite) = answerInvite(invite, true)

    override fun declineInvite(invite: GroupInvite) = answerInvite(invite, false)

    private fun answerInvite(
        invite: GroupInvite,
        join: Boolean,
    ) = on {
        val i = invite.data.unhexOrNull()?.let { EventId(Bytes.of(it)) } ?: return@on
        author(accountGraph, Content.AnswerInvite(i, join, null))
    }

    override fun inviteFriend(
        group: GroupId,
        friend: FriendKey,
    ) = on {
        val chat = chatOf(group) ?: return@on
        val pk = keyOf(friend.hex) ?: return@on
        author(accountGraph, Content.InviteToChat(chat, pk))
    }

    override fun mute(
        friend: FriendKey,
        mute: Mute?,
    ) = on { keyOf(friend.hex)?.let { setMute(friendGraph(it), mute) } }

    override fun muteGroup(
        group: GroupId,
        mute: Mute?,
    ) = on { graphOf(group)?.let { setMute(it, mute) } }

    private fun setMute(
        graph: GraphId,
        mute: Mute?,
    ) = setSetting(graph, MUTE_KIND, mute?.let { Setting.Mute(it.until?.toULong(), it.mentions) })

    /** Write a setting for a conversation, or clear it (null). Fields from newer clients stay. */
    private fun setSetting(
        graph: GraphId,
        kind: ULong,
        new: Setting?,
    ) {
        val scope = Scope.Conversation(graph)
        val content =
            if (new == null) {
                Content.ClearSetting(scope, kind.toUInt())
            } else {
                Content.SettingContent(scope, setting(graph, kind)?.with(new) ?: Kept(new))
            }
        author(accountGraph, content)
    }

    override fun setDraft(
        friend: FriendKey,
        draft: Draft,
    ) = on {
        if (local[friend]?.draft == draft) return@on
        store.addFriend(friend)
        store.setFriendDraft(friend, draft)
        local = store.friends()
        publish()
    }

    override fun setGroupDraft(
        group: GroupId,
        draft: Draft,
    ) = on {
        if (localGroups[group]?.draft == draft) return@on
        store.addGroup(group, GroupKind.GROUP)
        store.setGroupDraft(group, draft)
        localGroups = store.groups()
        publish()
    }

    override suspend fun calls(limit: Int): List<Message> =
        withContext(thread) {
            val friends = friendKeys().associateBy { friendGraph(it) }
            store.callEvents(limit).mapNotNull { e ->
                val pk = friends[e.event.graph] ?: return@mapNotNull null
                messagesOf(FriendKey(hexOf(pk)), listOf(e)).firstOrNull()
            }
        }

    override fun leaveGroup(group: GroupId) =
        on {
            val chat = chatOf(group) ?: return@on
            wish(Subject.Chat(chat), Value.Joined(false))
            if (groupChat?.group == group) groupChat = null
            publish()
        }

    override fun sendGroupMessage(
        group: GroupId,
        text: String,
        action: Boolean,
        to: Recipient?,
    ) = on {
        if (text.isBlank()) return@on
        val chat = chatOf(group) ?: return@on
        val kind = if (action) MessageKind.ACTION else MessageKind.NORMAL
        val bytes = Bytes.ofUtf8(text)
        val content =
            if (to != null) {
                Content.SendPrivately(keyOf(to.key) ?: return@on, sender(chat), bytes, kind)
            } else {
                Content.Send(sender(chat), bytes, kind)
            }
        author(GraphId.chat(chat), content)
    }

    override fun setIgnored(
        group: GroupId,
        peer: String,
        ignored: Boolean,
    ) = on {
        store.setIgnored(group, peer, ignored)
        localGroups = store.groups()
        summarize(setOfNotNull(graphOf(group)))
        refreshChats()
        publish()
    }

    override fun setHideAfterZero(
        friend: FriendKey,
        hide: Boolean,
    ) = on {
        store.addFriend(friend)
        store.setHideAfterZero(friend, hide)
        local = store.friends()
        publish()
    }

    override fun setPicturesAsQoi(
        friend: FriendKey,
        qoi: Boolean,
    ) = on {
        // Sending them as they are is the default.
        keyOf(friend.hex)?.let { setSetting(friendGraph(it), PICTURES_KIND, if (qoi) Setting.PictureFormat(PictureEncoding.QOI) else null) }
    }

    override fun setAutoAccept(bytes: Long) =
        on {
            store.setAutoAccept(bytes)
            autoAccept = bytes
            fetchBlobs()
            publish()
        }

    override fun setRelayBot(
        group: GroupId,
        bot: String?,
    ) = on {
        val chat = chatOf(group) ?: return@on
        val pk = bot?.let(::keyOf) ?: account.relayBots[chat] ?: return@on
        author(accountGraph, Content.RelayBot(chat, pk, bot != null))
    }

    override suspend fun groupHistory(
        group: GroupId,
        limit: Int,
    ): List<GroupMessage> = withContext(thread) { groupPage(group, null, limit).first }

    override fun setNickname(
        friend: FriendKey,
        nickname: String,
    ) = on {
        store.addFriend(friend)
        store.setNickname(friend, nickname)
        local = store.friends()
        publish()
    }

    private fun chatWish(
        group: GroupId,
        value: Value,
    ) = on { chatOf(group)?.let { wish(Subject.Chat(it), value) } }

    override fun setTopic(
        group: GroupId,
        topic: String,
    ) = chatWish(group, Value.Topic(topic))

    override fun setGroupPrivacy(
        group: GroupId,
        private: Boolean,
    ) = chatWish(group, Value.PrivacyValue(if (private) Privacy.PRIVATE else Privacy.PUBLIC))

    override fun setGroupPassword(
        group: GroupId,
        password: String,
    ) = chatWish(group, Value.Password(password))

    override fun setPeerLimit(
        group: GroupId,
        limit: Int,
    ) = chatWish(group, Value.PeerLimit(limit.toUInt()))

    override fun setTopicLock(
        group: GroupId,
        locked: Boolean,
    ) = chatWish(group, Value.TopicLock(locked))

    private fun peerWish(
        group: GroupId,
        peer: String,
        value: Value,
    ) = on {
        val chat = chatOf(group) ?: return@on
        val pk = keyOf(peer) ?: return@on
        wish(Subject.Peer(chat, pk), value)
    }

    override fun setRole(
        group: GroupId,
        peer: String,
        role: ToxGroupRole,
    ) = peerWish(group, peer, Value.RoleValue(syncRole(role)))

    override fun kick(
        group: GroupId,
        peer: String,
    ) = peerWish(group, peer, Value.Present(false))

    override fun openGroup(group: GroupId?) =
        on {
            groupChat = group?.let { GroupChat(it, emptyList(), false) }
            groupOldest = null
            groupWaiting = false
            refreshChats()
            readToEnd()
            publish()
        }

    override fun loadOlderGroupMessages() =
        on {
            val open = groupChat ?: return@on
            val graph = graphOf(open.group) ?: return@on
            val (older, oldest) = groupPage(open.group, groupOldest, PAGE)
            if (older.isEmpty()) {
                val asking = replica.older(graph)
                groupWaiting = groupWaiting || asking.isNotEmpty()
                sendToHome(asking)
                return@on
            }
            groupChat = open.copy(messages = older + open.messages, hasOlder = hasOlder(graph, GROUP_SHOWN, oldest))
            groupOldest = oldest
            publish()
        }

    override fun call(
        friend: FriendKey,
        video: Boolean,
    ) = on { calls.call(friend, video) }

    override fun answer(video: Boolean) = on { calls.answer(video) }

    override fun hangUp() = on { calls.hangUp() }

    override fun setMuted(muted: Boolean) = on { calls.setMuted(muted) }

    override fun setVideo(video: Boolean) = on { calls.setVideo(video) }

    override fun switchCamera() = on { calls.switchCamera() }

    override fun setOutput(output: AudioOutput) = on { calls.setOutput(output) }

    override fun send(
        friend: FriendKey,
        text: String,
        action: Boolean,
    ) = on {
        if (text.isBlank()) return@on
        val pk = keyOf(friend.hex) ?: return@on
        // The home splits it as Tox needs.
        author(friendGraph(pk), Content.Send(sender(null), Bytes.ofUtf8(text), if (action) MessageKind.ACTION else MessageKind.NORMAL))
    }

    override suspend fun addFriend(
        id: String,
        message: String,
    ): String? =
        withContext(thread) {
            val bytes = id.trim().removePrefix("tox:").unhexOrNull()
            if (bytes == null || bytes.size != ADDRESS_SIZE) return@withContext "A Tox ID is ${ADDRESS_SIZE * 2} hex digits."
            val pk = PublicKey(Bytes.of(bytes.copyOf(PUBLIC_KEY_SIZE)))
            if (pk == link.account) return@withContext "That's your own Tox ID."
            if (account.friends[pk]?.wanted == true) return@withContext "You've already added this friend."
            val nospam =
                bytes.copyOfRange(PUBLIC_KEY_SIZE, PUBLIC_KEY_SIZE + NOSPAM_SIZE).fold(0u) { n, b ->
                    n * 256u +
                        (b.toInt() and 0xff).toUInt()
                }
            author(accountGraph, Content.WantFriend(pk, message.ifEmpty { null }, nospam))
            null
        }

    override fun accept(request: FriendRequest) =
        on {
            keyOf(request.key.hex)?.let { author(accountGraph, Content.WantFriend(it, null, null)) }
        }

    override fun decline(request: FriendRequest) = on { keyOf(request.key.hex)?.let { author(accountGraph, Content.UnwantFriend(it)) } }

    override fun delete(friend: FriendKey) =
        on {
            val pk = keyOf(friend.hex) ?: return@on
            if (chat?.friend == friend) chat = null
            author(accountGraph, Content.UnwantFriend(pk))
        }

    override fun setName(name: String) = on { wish(Subject.Account, Value.Name(name)) }

    override fun setStatusMessage(message: String) = on { wish(Subject.Account, Value.StatusMessage(message)) }

    override fun setStatus(status: ToxUserStatus) = on { wish(Subject.Account, Value.Status(syncStatus(status))) }

    override fun open(friend: FriendKey?) =
        on {
            chat = friend?.let { Chat(it, emptyList(), false) }
            chatOldest = null
            chatWaiting = false
            refreshChats()
            friend?.let { platform.clearNotifications(id, it) }
            readToEnd()
            fetchBlobs()
            publish()
        }

    override fun loadOlder() =
        on {
            val open = chat ?: return@on
            val graph = keyOf(open.friend.hex)?.let(::friendGraph) ?: return@on
            val (older, oldest) = friendPage(open.friend, chatOldest, PAGE)
            if (older.isEmpty()) {
                // The rest is on the home. The answer shows up when it comes.
                val asking = replica.older(graph)
                chatWaiting = chatWaiting || asking.isNotEmpty()
                sendToHome(asking)
                return@on
            }
            chat = open.copy(messages = older + open.messages, hasOlder = hasOlder(graph, FRIEND_SHOWN, oldest))
            chatOldest = oldest
            publish()
        }

    override fun setVisible(visible: Boolean) =
        on {
            this.visible = visible
            readToEnd()
            publish()
        }

    override fun setTyping(
        friend: FriendKey,
        typing: Boolean,
    ) {}

    override suspend fun pairDevice(): String? = null

    override fun removeDevice(key: String) =
        on {
            val pk = keyOf(key)?.takeIf { it != link.account && it in account.devices } ?: return@on
            author(accountGraph, Content.DeviceGone(pk))
        }

    override fun updateSettings(settings: Settings) =
        on {
            if (settings == this.settings) return@on
            store.saveSettings(settings)
            restart = true
            this.settings = settings
            publish()
        }

    private companion object {
        const val PROFILE = "profile.tox"
        const val PAGE = 100
        const val BOOTSTRAP_INTERVAL_MS = 10_000L
        const val PROGRESS_INTERVAL_MS = 250L

        const val ADDRESS_SIZE = 38
        const val NOSPAM_SIZE = 4
        const val MILLIS = 1000

        /** Bytes of randomness in the names of files on their way to the blobs. */
        const val DIR_ID = 8

        /** Our picture's width and height: enough for the largest place it's shown. */
        const val AVATAR_PIXELS = 256

        /** The content tags of what a chat shows. */
        val FRIEND_SHOWN = setOf(0uL, 1uL, 5uL, 8uL)
        val GROUP_SHOWN = setOf(0uL, 1uL, 5uL, 10uL, 11uL)

        /** The content tags of what friends send us, which may be unread. */
        val THEIRS = setOf(0uL, 5uL, 8uL, 10uL)

        val MUTE_KIND = Setting.Mute(null, false).kind
        val PICTURES_KIND = Setting.PictureFormat(PictureEncoding.ORIGINAL).kind
    }
}

/** Gets the friends of the account, leaving out all devices. */
internal fun AccountState.friendKeys(
    account: PublicKey,
    device: PublicKey,
): List<PublicKey> =
    friends
        .filter { (pk, f) -> f.wanted && pk !in devices && pk != device && pk != account }
        .keys
        .toList()

/** Gets the files in [offered] that a device accepts without asking. These are files from friends, up to [autoAccept] bytes, that nobody answered and that have not ended. */
internal fun Store.autoAccepted(
    offered: List<StoredEvent>,
    friendChats: Set<GraphId>,
    autoAccept: Long,
): List<StoredEvent> =
    offered.filter { e ->
        val c = e.event.content as? Content.File
        c != null &&
            c.incoming &&
            c.size.toLong() <= autoAccept &&
            e.event.graph in friendChats &&
            eventsAbout(listOf(e.id)).none { it.event.content is Content.FileEnded || it.event.content is Content.FileAnswered }
    }

/** The state of the link between a linked profile and the home. */
data class Linked(
    /** The home's Tox address. */
    val home: String,
    /** Whether the home has taken this device in yet. */
    val paired: Boolean,
    /** Whether the home is in touch now. */
    val connected: Boolean,
)

data class Device(
    val key: String,
    val name: String,
    /** This one. */
    val self: Boolean,
    val home: Boolean,
    /** Whether the device is online. Null if this device does not know. */
    val online: Boolean? = null,
)
