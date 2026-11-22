package chat.tox.ktox

import chat.tox.share.Info
import chat.tox.share.Packet
import chat.tox.sync.BlobId
import chat.tox.sync.Bytes
import chat.tox.sync.CallAction
import chat.tox.sync.Content
import chat.tox.sync.EventId
import chat.tox.sync.Frame
import chat.tox.sync.GraphId
import chat.tox.sync.PublicKey
import chat.tox.sync.SessionMessage
import im.tox.tox4j.core.ToxCoreConstants
import im.tox.tox4j.core.ToxCoreEvent
import im.tox.tox4j.core.data.ToxAddress
import im.tox.tox4j.core.data.ToxConferenceNumber
import im.tox.tox4j.core.data.ToxConferencePeerNumber
import im.tox.tox4j.core.data.ToxDhtId
import im.tox.tox4j.core.data.ToxFileId
import im.tox.tox4j.core.data.ToxFileNumber
import im.tox.tox4j.core.data.ToxFriendMessageId
import im.tox.tox4j.core.data.ToxFriendNumber
import im.tox.tox4j.core.data.ToxGroupChatId
import im.tox.tox4j.core.data.ToxGroupMessageId
import im.tox.tox4j.core.data.ToxGroupNumber
import im.tox.tox4j.core.data.ToxGroupPeerNumber
import im.tox.tox4j.core.data.ToxPort
import im.tox.tox4j.core.data.ToxPublicKey
import im.tox.tox4j.core.enums.ToxConferenceType
import im.tox.tox4j.core.enums.ToxConnection
import im.tox.tox4j.core.enums.ToxFileControl
import im.tox.tox4j.core.enums.ToxFileKind
import im.tox.tox4j.core.enums.ToxGroupExitType
import im.tox.tox4j.core.enums.ToxGroupJoinFail
import im.tox.tox4j.core.enums.ToxGroupModEvent
import im.tox.tox4j.core.enums.ToxGroupPrivacyState
import im.tox.tox4j.core.enums.ToxGroupRole
import im.tox.tox4j.core.enums.ToxGroupTopicLock
import im.tox.tox4j.core.enums.ToxGroupVoiceState
import im.tox.tox4j.core.enums.ToxMessageType
import im.tox.tox4j.core.enums.ToxUserStatus
import im.tox.tox4j.core.exceptions.ToxBootstrapException
import im.tox.tox4j.core.exceptions.ToxConferenceInviteException
import im.tox.tox4j.core.exceptions.ToxConferenceJoinException
import im.tox.tox4j.core.exceptions.ToxConferenceNewException
import im.tox.tox4j.core.exceptions.ToxConferenceSendMessageException
import im.tox.tox4j.core.exceptions.ToxFileControlException
import im.tox.tox4j.core.exceptions.ToxFileSendChunkException
import im.tox.tox4j.core.exceptions.ToxFileSendException
import im.tox.tox4j.core.exceptions.ToxFriendAddException
import im.tox.tox4j.core.exceptions.ToxFriendCustomPacketException
import im.tox.tox4j.core.exceptions.ToxFriendSendMessageException
import im.tox.tox4j.core.exceptions.ToxGroupInviteAcceptException
import im.tox.tox4j.core.exceptions.ToxGroupInviteFriendException
import im.tox.tox4j.core.exceptions.ToxGroupJoinException
import im.tox.tox4j.core.exceptions.ToxGroupNewException
import im.tox.tox4j.core.exceptions.ToxGroupSendMessageException
import im.tox.tox4j.core.exceptions.ToxGroupSendPrivateMessageException
import im.tox.tox4j.core.exceptions.ToxGroupStateQueryException
import im.tox.tox4j.core.options.ProxyOptions
import im.tox.tox4j.core.options.SavedataOptions
import im.tox.tox4j.core.options.ToxOptions
import im.tox.tox4j.impl.jni.ToxAvImpl
import im.tox.tox4j.impl.jni.ToxCoreImpl
import im.tox.tox4j.impl.jni.ToxCryptoImpl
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
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import java.util.concurrent.Executors

/**
 * One Tox profile in [dir]: profile.tox for toxcore, chats.db for everything else, files/ for the files
 * in chats and avatars/ for friends' pictures.
 *
 * Tox and the store only run on one thread. The UI reads [state] and calls the functions here,
 * which do their work on that thread.
 */
class ToxClient internal constructor(
    private val dir: File,
    override val id: ProfileId,
    private val platform: Platform,
    /** The one call there can be, which all profiles share. */
    override val line: CallLine,
    /** Where to join the network: the built-in list, or a test's own nodes. */
    private val nodes: List<Node>,
) : Client {
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "tox").apply { isDaemon = true } }
    private val thread = executor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + thread)

    private val mutableState = MutableStateFlow(ClientState())
    override val state: StateFlow<ClientState> = mutableState.asStateFlow()

    private val files = File(dir, "files")
    private val avatars = File(dir, "avatars")
    private val ownAvatar = File(dir, "avatar.png")

    // Everything below belongs to the Tox thread.
    private lateinit var store: Store
    private lateinit var tox: ToxCoreImpl
    private var settings = Settings()
    private var autoAccept = DEFAULT_AUTO_ACCEPT
    private var profile = Profile()
    private val friends = LinkedHashMap<FriendKey, Friend>()
    private val numbers = HashMap<FriendKey, ToxFriendNumber>()
    private val keys = HashMap<ToxFriendNumber, FriendKey>()
    private var requests = listOf<FriendRequest>()
    private var chat: Chat? = null
    private var visible = false

    /** Messages toxcore sent and hasn't confirmed, by friend. toxcore forgets them when the friend goes offline. */
    private val receipts = HashMap<FriendKey, HashMap<ToxFriendMessageId, MessageId>>()

    /** The files moving now. toxcore forgets them when the friend goes offline; the store keeps how far they got. */
    private val transfers = HashMap<TransferKey, Transfer>()
    private var progressChanged = false
    private var lastProgress = 0L

    private val groups = LinkedHashMap<GroupId, Group>()
    private val groupNumbers = HashMap<GroupId, ToxGroupNumber>()
    private val groupIds = HashMap<ToxGroupNumber, GroupId>()

    /** Who's in each group now, by their number there. toxcore tells us again after each (re)join. */
    private val peers = HashMap<GroupId, HashMap<ToxGroupPeerNumber, Peer>>()

    /** Conferences are [groups] too, with these numbers. Their peer lists come from toxcore as a whole. */
    private val conferenceNumbers = HashMap<GroupId, ToxConferenceNumber>()
    private val conferenceIds = HashMap<ToxConferenceNumber, GroupId>()
    private var invites = listOf<GroupInvite>()
    private var groupChat: GroupChat? = null

    private val calls =
        Calls(
            id,
            line,
            platform,
            post = { scope.launch { it() } },
            number = numbers::get,
            key = keys::get,
            friend = friends::get,
            changed = ::publish,
            ended = ::noteCall,
        )

    override val callVideo: CallVideo get() = calls.video

    /** Set once the first device pairs. */
    private var homeSide: HomeSide? = null
    private var homeDirty = false

    /** Packets for each device that toxcore had no room for yet. */
    private val packets = HashMap<ToxFriendNumber, ArrayDeque<ByteArray>>()

    private lateinit var groupFiles: GroupFiles
    private var groupProgress = mapOf<MessageId, Long>()
    private var lastShareTick = 0L

    /** Blobs to and from the devices. */
    private val blobs = BlobTransfers(File(dir, "blobs"))

    /** Device files waiting for their blobs, and a new avatar from a device. */
    private val waitingFiles = HashMap<BlobId, MutableList<DeviceFile>>()
    private var waitingAvatar: BlobId? = null

    private val waitingGroupFiles = HashMap<BlobId, MutableList<DeviceGroupFile>>()

    private class DeviceGroupFile(
        val event: EventId,
        val group: GroupId,
        val name: String,
    )

    private class DeviceFile(
        val event: EventId,
        val friend: FriendKey,
        val name: String,
    )

    private var unsaved = false
    private var restart = false
    private var lastBootstrap = 0L

    private data class TransferKey(
        val friend: FriendKey,
        val file: ToxFileNumber,
    )

    /** A file moving now: a chat's file, or an avatar if [message] is null. */
    private class Transfer(
        val message: MessageId?,
        val outgoing: Boolean,
        val file: File,
        val size: Long,
        var done: Long,
    ) {
        var channel: FileChannel? = null

        fun close() {
            channel?.close()
            channel = null
        }
    }

    override fun start() {
        scope.launch { run() }
    }

    override fun close() {
        runBlocking(thread) {
            // The loop and queued commands use Tox after their waits.
            scope.coroutineContext.job.cancelAndJoin()
            if (::tox.isInitialized) {
                calls.stop()
                save()
                friends.keys.toList().forEach(::stopTransfers)
                tox.close()
            }
            if (::store.isInitialized) store.close()
        }
        executor.shutdown()
    }

    private suspend fun run() {
        dir.mkdirs()
        try {
            store = Store(File(dir, "chats.db").path, platform::openDatabase)
        } catch (e: StorageLocked) {
            mutableState.value = ClientState(problem = e.message)
            return
        }
        settings = store.settings()
        autoAccept = store.autoAccept()
        groupFiles = GroupFiles(files, store, ::sendGroupPacket, ::groupFileChanged, ::groupFileArrived)
        requests = store.requests()
        invites = store.invites()
        while (true) {
            try {
                open()
            } catch (e: StorageLocked) {
                mutableState.value = ClientState(problem = e.message)
                return
            }
            while (!restart) {
                tox.iterate().forEach(::on)
                calls.iterate()
                if (groupFiles.busy || System.currentTimeMillis() - lastShareTick >= SHARE_TICK_MS) {
                    lastShareTick = System.currentTimeMillis()
                    groupFiles.tick(autoAccept)
                }
                if (homeDirty) {
                    homeDirty = false
                    homeSide?.reconcile(mutableState.value)
                }
                flushPackets()
                bootstrap()
                if (unsaved) save()
                if (progressChanged && System.currentTimeMillis() - lastProgress >= PROGRESS_INTERVAL_MS) publish()
                // toxav says 0 while decoding falls behind: then what's queued here (sound, pictures, the user's
                // taps) goes first, else the loop would spin and starve it.
                val wait = minOf(tox.iterationInterval, calls.iterationInterval).toLong()
                if (wait > 0) delay(wait) else yield()
            }
            calls.stop()
            save()
            friends.keys.toList().forEach(::stopTransfers)
            tox.close()
            restart = false
        }
    }

    private fun open() {
        val profileFile = File(dir, PROFILE)
        val savedata = if (profileFile.exists()) SavedataOptions.ToxSave(platform.unseal(profileFile.readBytes())) else SavedataOptions.None
        tox = ToxCoreImpl(toxOptions(settings, savedata))
        blobs.tox = tox
        // Written at once, new or not: phones then seal a save that older kTox kept plain.
        save()
        calls.start(ToxAvImpl(tox))
        profile =
            Profile(
                address = tox.address.toByteArray().hex(),
                name = tox.name.decode(),
                statusMessage = tox.statusMessage.decode(),
                status = tox.status,
                avatar = picture(ownAvatar),
            )
        val stored = store.friends()
        friends.clear()
        numbers.clear()
        keys.clear()
        receipts.clear()
        transfers.clear()
        for (number in tox.friendList) {
            val key = FriendKey(tox.friendGetPublicKey(number).toByteArray().hex())
            store.addFriend(key)
            numbers[key] = number
            keys[number] = key
            friends[key] = newFriend(key, stored[key] ?: StoredFriend("", "", 0))
        }
        loadGroups()
        packets.clear()
        homeSide = null
        val account = GraphId.account(accountKey())
        if (store.hasEvents(account)) homeSide = newHomeSide()
        lastBootstrap = 0
        publish()
    }

    private fun accountKey() = PublicKey(Bytes.of(tox.publicKey.toByteArray()))

    private fun newHomeSide() = HomeSide(forHome, store, Home(accountKey(), store, ::sendToDevice))

    /** This client for its [HomeSide], with the calls only the home makes. */
    private val forHome: HomeClient =
        object : HomeClient, Client by this {
            override fun addFriendFor(
                pk: PublicKey,
                nospam: UInt?,
                message: String,
            ) = this@ToxClient.addFriendFor(pk, nospam, message)

            override fun dropInvite(invite: GroupInvite) = this@ToxClient.dropInvite(invite)

            override fun foundConference(name: String) = this@ToxClient.foundConference(name)

            override fun foundGroup(
                name: String,
                private: Boolean,
            ) = this@ToxClient.foundGroup(name, private)

            override fun joinFor(
                chatId: ByteArray,
                password: String,
            ) = this@ToxClient.joinFor(chatId, password)

            override fun joinInvite(
                invite: GroupInvite,
                password: String,
            ) = this@ToxClient.joinInvite(invite, password)

            override fun readGroupHere(group: GroupId) = this@ToxClient.readGroupHere(group)

            override fun readHere(friend: FriendKey) = this@ToxClient.readHere(friend)

            override fun sendFileFor(
                event: EventId,
                device: PublicKey,
                friend: FriendKey,
                name: String,
                blob: BlobId,
            ) = this@ToxClient.sendFileFor(event, device, friend, name, blob)

            override fun sendFor(
                event: EventId,
                friend: FriendKey,
                text: String,
                action: Boolean,
            ) = this@ToxClient.sendFor(event, friend, text, action)

            override fun sendGroupFor(
                event: EventId,
                group: GroupId,
                text: String,
                action: Boolean,
                to: Recipient?,
            ) = this@ToxClient.sendGroupFor(event, group, text, action, to)

            override fun setAvatarFor(
                device: PublicKey,
                blob: BlobId?,
            ) = this@ToxClient.setAvatarFor(device, blob)

            override fun shareFileFor(
                event: EventId,
                device: PublicKey,
                group: GroupId,
                name: String,
                blob: BlobId,
            ) = this@ToxClient.shareFileFor(event, device, group, name, blob)
        }

    private fun deviceKey(key: FriendKey) = keyOf(key.hex)?.takeIf { homeSide?.home?.isDevice(it) == true }

    private fun sendToDevice(
        pk: PublicKey,
        messages: List<SessionMessage>,
    ) {
        val number = numbers[FriendKey(hexOf(pk))] ?: return
        val queue = packets.getOrPut(number) { ArrayDeque() }
        for (message in messages) Frame.frames(message.encode()).forEach { queue.addLast(it.toByteArray()) }
        flushPackets()
    }

    /** Hands toxcore the packets for the devices that it has room for. The rest wait for the next turn. */
    private fun flushPackets() {
        for ((number, queue) in packets) {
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

    override suspend fun pairDevice(): String? =
        withContext(thread) {
            val side =
                homeSide ?: newHomeSide().also {
                    homeSide = it
                    it.home.named(accountKey(), deviceLabel(platform))
                    it.backfill(mutableState.value)
                }
            val link = "tox:${profile.address}?pair=${side.home.newPairing()}"
            publish()
            link
        }

    override fun removeDevice(key: String) =
        on {
            val side = homeSide ?: return@on
            val pk = keyOf(key)?.takeIf(side.home::isDevice) ?: return@on
            side.home.write(side.home.graph, Content.DeviceGone(pk))
            delete(FriendKey(hexOf(pk)))
        }

    /** A new device with the pairing code becomes a friend and a device of the account. */
    private fun pair(pk: ToxPublicKey) {
        val side = homeSide ?: return
        val number =
            try {
                tox.friendAddNorequest(pk)
            } catch (_: ToxFriendAddException) {
                return
            }
        val key = PublicKey(Bytes.of(pk.toByteArray()))
        side.home.named(key, "")
        addFriendNumber(number)
    }

    /** The groups from the save. */
    private fun loadGroups() {
        groups.clear()
        groupNumbers.clear()
        groupIds.clear()
        peers.clear()
        conferenceNumbers.clear()
        conferenceIds.clear()
        val stored = store.groups()
        for (number in tox.groupList) {
            val id = GroupId(tox.groupGetChatId(number).toByteArray().hex())
            addGroup(number, id, stored[id])
        }
        for (number in tox.conferenceChatlist) conferenceOf(number, stored)
    }

    private fun addGroup(
        number: ToxGroupNumber,
        id: GroupId,
        stored: StoredGroup?,
    ) {
        store.addGroup(id, GroupKind.GROUP)
        groupNumbers[id] = number
        groupIds[number] = id
        peers[id] = HashMap()
        groups[id] = newGroup(id, GroupKind.GROUP, stored)
        refreshGroup(id)
    }

    /** The initial state of a group or conference, before any toxcore queries. */
    private fun newGroup(
        id: GroupId,
        kind: GroupKind,
        stored: StoredGroup?,
    ) = Group(
        id = id,
        name = "",
        topic = "",
        privacy = ToxGroupPrivacyState.PUBLIC,
        connected = false,
        peers = emptyList(),
        selfRole = ToxGroupRole.USER,
        password = "",
        peerLimit = 0,
        topicLocked = false,
        unread = stored?.unread ?: 0,
        last = store.lastGroupMessage(id),
        problem = null,
        mute = stored?.mute,
        draft = stored?.draft ?: Draft(),
        kind = kind,
        relayBot = stored?.relayBot,
        ignored = stored?.ignored.orEmpty(),
    )

    /** The conference of a conference event; learns conferences toxcore made itself, as on joining. */
    private fun conferenceOf(
        number: ToxConferenceNumber,
        stored: Map<GroupId, StoredGroup>? = null,
    ): GroupId? {
        conferenceIds[number]?.let { return it }
        val id = runCatching { GroupId(tox.conferenceGetId(number).toByteArray().hex()) }.getOrNull() ?: return null
        val type = runCatching { tox.conferenceGetType(number) }.getOrDefault(ToxConferenceType.TEXT)
        val kind = if (type == ToxConferenceType.AV) GroupKind.AUDIO_CONFERENCE else GroupKind.CONFERENCE
        store.addGroup(id, kind)
        conferenceNumbers[id] = number
        conferenceIds[number] = id
        groups[id] = newGroup(id, kind, (stored ?: store.groups())[id])
        refreshConference(id)
        return id
    }

    /**
     * Reads the title and peer list of a conference from toxcore. Messages only go out while another peer is
     * there.
     */
    private fun refreshConference(id: GroupId) {
        val number = conferenceNumbers[id] ?: return
        val group = groups[id] ?: return
        val everyone =
            (0 until runCatching { tox.conferencePeerCount(number) }.getOrDefault(0)).mapNotNull { i ->
                val peer = ToxConferencePeerNumber(i)
                runCatching {
                    val ours = tox.conferencePeerNumberIsOurs(number, peer)
                    Peer(
                        key = tox.conferencePeerGetPublicKey(number, peer).toByteArray().hex(),
                        name = if (ours) profile.name else tox.conferencePeerGetName(number, peer).decode(),
                        role = ToxGroupRole.USER,
                        status = ToxUserStatus.NONE,
                        self = ours,
                    )
                }.getOrNull()
            }
        groups[id] =
            group.copy(
                name = runCatching { tox.conferenceGetTitle(number).decode() }.getOrDefault(group.name),
                connected = everyone.any { !it.self },
                peers = everyone.sortedBy { it.displayName.lowercase() },
            )
        publish()
    }

    /** Reads what toxcore knows about a group now. */
    private fun refreshGroup(id: GroupId) {
        val number = groupNumbers[id] ?: return
        val group = groups[id] ?: return
        groups[id] =
            try {
                group.copy(
                    name = tox.groupGetName(number).decode(),
                    topic = tox.groupGetTopic(number).decode(),
                    privacy = tox.groupGetPrivacyState(number),
                    connected = tox.groupIsConnected(number),
                    selfRole = tox.groupSelfGetRole(number),
                    password = tox.groupGetPassword(number).decode(),
                    peerLimit = tox.groupGetPeerLimit(number),
                    topicLocked = tox.groupGetTopicLock(number) == ToxGroupTopicLock.ENABLED,
                )
            } catch (_: ToxGroupStateQueryException) {
                group
            }
        publishPeers(id)
    }

    /** Shows a group's people, us among them, moderators first. */
    private fun publishPeers(id: GroupId) {
        val number = groupNumbers[id] ?: return
        val group = groups[id] ?: return
        val self =
            runCatching {
                Peer(
                    key = tox.groupSelfGetPublicKey(number).toByteArray().hex(),
                    name = tox.groupSelfGetName(number).decode(),
                    role = tox.groupSelfGetRole(number),
                    status = tox.groupSelfGetStatus(number),
                    self = true,
                )
            }.getOrNull()
        val everyone = peers[id].orEmpty().values + listOfNotNull(self.takeIf { group.connected })
        groups[id] = group.copy(peers = everyone.sortedWith(compareBy<Peer> { it.role.ordinal }.thenBy { it.displayName.lowercase() }))
        publish()
    }

    private fun peer(
        id: GroupId,
        number: ToxGroupNumber,
        peer: ToxGroupPeerNumber,
    ): Peer? =
        runCatching {
            Peer(
                key = tox.groupPeerGetPublicKey(number, peer).toByteArray().hex(),
                name = tox.groupPeerGetName(number, peer).decode(),
                role = tox.groupPeerGetRole(number, peer),
                status = tox.groupPeerGetStatus(number, peer),
                self = false,
            )
        }.getOrNull().also { if (it != null) peers.getOrPut(id) { HashMap() }[peer] = it }

    /** The group number of a group event, as our group; learns groups toxcore made itself. */
    private fun groupOf(number: ToxGroupNumber): GroupId? {
        groupIds[number]?.let { return it }
        val id = runCatching { GroupId(tox.groupGetChatId(number).toByteArray().hex()) }.getOrNull() ?: return null
        addGroup(number, id, null)
        return id
    }

    private fun newFriend(
        key: FriendKey,
        stored: StoredFriend,
    ) = Friend(
        key = key,
        name = stored.name,
        statusMessage = stored.statusMessage,
        status = ToxUserStatus.NONE,
        connection = ToxConnection.NONE,
        typing = false,
        unread = stored.unread,
        last = store.lastMessage(key),
        avatar = stored.avatarHash.takeIf { it.isNotEmpty() }?.let { Picture(avatarFile(key), it) },
        mute = stored.mute,
        draft = stored.draft,
        nickname = stored.nickname,
        hideAfterZero = stored.hideAfterZero,
        picturesAsQoi = stored.picturesAsQoi,
    )

    private fun avatarFile(key: FriendKey) = File(avatars, "${key.hex}.png")

    private fun picture(file: File): Picture? = if (file.exists()) Picture(file, ToxCryptoImpl.hash(file.readBytes()).hex()) else null

    /** While offline, asks a few nodes from the built-in list every so often. */
    private fun bootstrap() {
        val now = System.currentTimeMillis()
        if (profile.connection != ToxConnection.NONE || now - lastBootstrap < BOOTSTRAP_INTERVAL_MS) return
        lastBootstrap = now
        bootstrap(tox, settings, nodes)
    }

    private fun save() {
        writeAtomically(File(dir, PROFILE), platform.seal(tox.savedata))
        unsaved = false
    }

    private fun publish() {
        mutableState.value =
            ClientState(
                profile = profile,
                friends =
                    friends.values
                        .filter { deviceKey(it.key) == null }
                        .sortedWith(compareByDescending<Friend> { it.last?.time ?: 0L }.thenBy { it.displayName }),
                requests = requests,
                settings = settings,
                autoAccept = autoAccept,
                chat = chat,
                progress = transfers.values.mapNotNull { t -> t.message?.let { it to t.done } }.toMap(),
                groupProgress = groupProgress,
                groups = groups.values.toList(),
                invites = invites,
                groupChat = groupChat,
                call = calls.call,
                devices =
                    homeSide
                        ?.home
                        ?.let { h ->
                            h.devices.map { (pk, name) ->
                                Device(
                                    hexOf(pk),
                                    name,
                                    self = pk == h.account,
                                    home = pk == h.account,
                                    online = pk == h.account || friends[FriendKey(hexOf(pk))]?.online == true,
                                )
                            }
                        }.orEmpty(),
                loaded = true,
            )
        homeDirty = homeSide != null
        progressChanged = false
        lastProgress = System.currentTimeMillis()
    }

    private fun updateFriend(
        key: FriendKey,
        change: (Friend) -> Friend,
    ) {
        friends[key]?.let { friends[key] = change(it) }
        publish()
    }

    /** This client as a node on this machine, for other clients to bootstrap from. */
    internal suspend fun localNode(): Node =
        withContext(thread) { Node("127.0.0.1", tox.udpPort.value, emptyList(), tox.dhtId.toByteArray().hex()) }

    private fun on(event: ToxCoreEvent) {
        when (event) {
            is ToxCoreEvent.SelfConnectionStatus -> {
                event.handle()
            }

            is ToxCoreEvent.FriendRequest -> {
                event.handle()
            }

            is ToxCoreEvent.FriendMessage -> {
                event.handle()
            }

            is ToxCoreEvent.FriendName -> {
                event.handle()
            }

            is ToxCoreEvent.FriendStatusMessage -> {
                event.handle()
            }

            is ToxCoreEvent.FriendStatus -> {
                event.handle()
            }

            is ToxCoreEvent.FriendConnectionStatus -> {
                event.handle()
            }

            is ToxCoreEvent.FriendTyping -> {
                event.handle()
            }

            is ToxCoreEvent.FriendReadReceipt -> {
                event.handle()
            }

            is ToxCoreEvent.FileRecv -> {
                event.handle()
            }

            is ToxCoreEvent.FileRecvChunk -> {
                event.handle()
            }

            is ToxCoreEvent.FileRecvControl -> {
                event.handle()
            }

            is ToxCoreEvent.FileChunkRequest -> {
                event.handle()
            }

            is ToxCoreEvent.GroupInvite -> {
                event.handle()
            }

            is ToxCoreEvent.GroupSelfJoin -> {
                event.handle()
            }

            is ToxCoreEvent.GroupJoinFail -> {
                event.handle()
            }

            is ToxCoreEvent.GroupPeerJoin -> {
                event.handle()
            }

            is ToxCoreEvent.GroupPeerExit -> {
                event.handle()
            }

            is ToxCoreEvent.GroupPeerName -> {
                event.handle()
            }

            is ToxCoreEvent.GroupPeerStatus -> {
                event.handle()
            }

            is ToxCoreEvent.GroupModeration -> {
                event.handle()
            }

            is ToxCoreEvent.GroupMessage -> {
                event.handle()
            }

            is ToxCoreEvent.GroupPrivateMessage -> {
                event.handle()
            }

            is ToxCoreEvent.GroupTopic -> {
                event.handle()
            }

            is ToxCoreEvent.GroupPrivacyState -> {
                event.handle()
            }

            is ToxCoreEvent.GroupPassword -> {
                event.handle()
            }

            is ToxCoreEvent.GroupPeerLimit -> {
                event.handle()
            }

            is ToxCoreEvent.GroupTopicLock -> {
                event.handle()
            }

            is ToxCoreEvent.GroupVoiceState -> {
                event.handle()
            }

            is ToxCoreEvent.ConferenceInvite -> {
                event.handle()
            }

            is ToxCoreEvent.ConferenceMessage -> {
                event.handle()
            }

            is ToxCoreEvent.ConferenceTitle -> {
                conferenceChanged(event.conferenceNumber)
            }

            is ToxCoreEvent.ConferenceConnected -> {
                conferenceChanged(event.conferenceNumber)
            }

            is ToxCoreEvent.ConferencePeerListChanged -> {
                conferenceChanged(event.conferenceNumber)
            }

            is ToxCoreEvent.ConferencePeerName -> {
                conferenceChanged(event.conferenceNumber)
            }

            is ToxCoreEvent.FriendLosslessPacket -> {
                event.handle()
            }

            is ToxCoreEvent.FriendLossyPacket -> {
                Unit
            }

            is ToxCoreEvent.GroupCustomPacket -> {
                groupPacket(
                    groupNumber = event.groupNumber,
                    peer = event.peerNumber,
                    private = false,
                    data = event.data,
                )
            }

            is ToxCoreEvent.GroupCustomPrivatePacket -> {
                groupPacket(event.groupNumber, event.peerNumber, private = true, data = event.data)
            }
        }
    }

    private fun ToxCoreEvent.SelfConnectionStatus.handle() {
        profile = profile.copy(connection = connectionStatus)
        publish()
    }

    private fun ToxCoreEvent.FriendRequest.handle() {
        if (homeSide?.home?.pairs(message.decode()) == true) {
            pair(publicKey)
            return
        }
        val request = FriendRequest(FriendKey(publicKey.toByteArray().hex()), message.decode(), System.currentTimeMillis())
        store.addRequest(request)
        requests = requests.filter { it.key != request.key } + request
        publish()
        platform.notifyRequest(id, request)
    }

    private fun ToxCoreEvent.FriendMessage.handle() {
        val key = keys[friendNumber] ?: return
        if (deviceKey(key) != null) return
        val now = System.currentTimeMillis()
        val message = store.addMessage(key, outgoing = false, action = type == ToxMessageType.ACTION, message.decode(), now, true)
        homeSide?.received(message, friends[key]?.name.orEmpty())
        received(message)
    }

    /** Sync messages from the account's devices. */
    private fun ToxCoreEvent.FriendLosslessPacket.handle() {
        val side = homeSide ?: return
        val pk = keys[friendNumber]?.let(::deviceKey) ?: return
        when (val taken = side.home.received(pk, data)) {
            is Home.Taken.Events -> {
                side.taken(taken.events, mutableState.value)
            }

            is Home.Taken.WantBlob -> {
                serveBlob(friendNumber, pk, taken.blob)
            }

            is Home.Taken.NoBlob -> {
                blobs.notThere(friendNumber, taken.blob).also { blobCame(taken.blob, false) }
            }

            is Home.Taken.Call -> {
                val friend = FriendKey(hexOf(taken.call.friend))
                when (val action = taken.call.action) {
                    is CallAction.Connect -> calls.connectDevice(friendNumber, friend, action.video)
                    CallAction.HangUp -> calls.hangUpDevice(friendNumber, friend)
                }
            }

            null -> {}
        }
    }

    private fun ToxCoreEvent.FriendName.handle() {
        val key = keys[friendNumber] ?: return
        deviceKey(key)?.let { homeSide?.home?.named(it, name.decode()) }
        store.setFriendName(key, name.decode())
        updateFriend(key) { it.copy(name = name.decode()) }
    }

    private fun ToxCoreEvent.FriendStatusMessage.handle() {
        val key = keys[friendNumber] ?: return
        store.setFriendStatusMessage(key, message.decode())
        updateFriend(key) { it.copy(statusMessage = message.decode()) }
    }

    private fun ToxCoreEvent.FriendStatus.handle() {
        val key = keys[friendNumber] ?: return
        updateFriend(key) { it.copy(status = status) }
    }

    private fun ToxCoreEvent.FriendConnectionStatus.handle() {
        val key = keys[friendNumber] ?: return
        val device = deviceKey(key)
        if (device != null) {
            updateFriend(key) { it.copy(connection = connectionStatus) }
            packets.remove(friendNumber)
            blobs.stop(friendNumber)
            if (connectionStatus == ToxConnection.NONE) homeSide?.home?.offline(device) else homeSide?.home?.online(device)
            return
        }
        val wasOnline = friends[key]?.online == true
        updateFriend(key) { it.copy(connection = connectionStatus, typing = false) }
        if (connectionStatus == ToxConnection.NONE) {
            receipts.remove(key)
            stopTransfers(key)
            calls.friendGone(key)
        } else if (!wasOnline) {
            store.undelivered(key).forEach(::sendToTox)
            // One we paused is offered again when we go on.
            store.unfinishedFiles(key, outgoing = true).filter { it.file?.state != FileState.PAUSED }.forEach(::offerFile)
            sendAvatar(key)
        }
    }

    private fun ToxCoreEvent.FriendTyping.handle() {
        val key = keys[friendNumber] ?: return
        updateFriend(key) { it.copy(typing = typing) }
    }

    private fun ToxCoreEvent.FriendReadReceipt.handle() {
        val key = keys[friendNumber] ?: return
        val id = receipts[key]?.remove(messageId) ?: return
        store.markDelivered(id)
        homeSide?.delivered(store.messageById(id))
        refresh(id)
    }

    private fun ToxCoreEvent.FileRecv.handle() {
        val key = keys[friendNumber] ?: return
        if (deviceKey(key) != null) {
            if (!blobs.offered(friendNumber, fileNumber, kind, fileSize)) {
                runCatching {
                    tox.fileControl(friendNumber, fileNumber, ToxFileControl.CANCEL)
                }
            }
            return
        }
        val fileId = tox.fileGetFileId(friendNumber, fileNumber).toByteArray().hex()
        if (kind == ToxFileKind.AVATAR) {
            receiveAvatar(key, fileNumber, fileSize, fileId)
        } else {
            receiveFile(key, fileNumber, fileSize, fileId, safeName(filename.decode()))
        }
    }

    private fun ToxCoreEvent.FileRecvChunk.handle() {
        if (blobs.isChunk(friendNumber, fileNumber)) {
            blobs.chunk(friendNumber, fileNumber, position, data)?.let { (blob, ok) -> blobCame(blob, ok) }
            return
        }
        val key = keys[friendNumber] ?: return
        val transfer = transfers[TransferKey(key, fileNumber)] ?: return
        if (data.isEmpty()) {
            finish(key, fileNumber, FileState.DONE)
            return
        }
        transfer.channel?.write(ByteBuffer.wrap(data), position)
        transfer.done = position + data.size
        progressChanged = true
    }

    private fun ToxCoreEvent.FileRecvControl.handle() {
        if (blobs.isChunk(friendNumber, fileNumber) || blobs.isServing(friendNumber, fileNumber)) {
            if (control == ToxFileControl.CANCEL) blobs.cancelled(friendNumber, fileNumber)?.let { blobCame(it, false) }
            return
        }
        val key = keys[friendNumber] ?: return
        val transfer = transfers[TransferKey(key, fileNumber)] ?: return
        when (control) {
            ToxFileControl.CANCEL -> {
                finish(key, fileNumber, FileState.CANCELLED)
            }

            ToxFileControl.RESUME -> {
                val id = transfer.message ?: return
                if (store.messageById(id).file?.state == FileState.PAUSED) {
                    // Accepted while paused here: send the pause again until we resume.
                    runCatching { tox.fileControl(friendNumber, fileNumber, ToxFileControl.PAUSE) }
                    return
                }
                store.setFileState(id, FileState.ACTIVE, transfer.done)
                refresh(id)
            }

            ToxFileControl.PAUSE -> {}
        }
    }

    private fun ToxCoreEvent.FileChunkRequest.handle() {
        if (blobs.isServing(friendNumber, fileNumber)) {
            blobs.request(friendNumber, fileNumber, position, length.toInt())
            return
        }
        val key = keys[friendNumber] ?: return
        val transfer = transfers[TransferKey(key, fileNumber)] ?: return
        if (length == 0L) {
            finish(key, fileNumber, FileState.DONE)
            return
        }
        val chunk = ByteBuffer.allocate(length.toInt())
        transfer.channel?.read(chunk, position)
        try {
            tox.fileSendChunk(friendNumber, fileNumber, position, chunk.array().copyOf(chunk.position()))
            transfer.done = position + length
            progressChanged = true
        } catch (_: ToxFileSendChunkException) {
            // toxcore asks for the chunk again.
        }
    }

    private fun ToxCoreEvent.GroupInvite.handle() {
        val friend = keys[friendNumber] ?: return
        val invite = GroupInvite(friend, groupName.decode(), inviteData.hex(), now())
        store.addInvite(invite)
        invites = invites.filterNot { it.friend == friend && it.name == invite.name } + invite
        publish()
        friends[friend]?.let { platform.notifyInvite(id, it, invite) }
    }

    private fun ToxCoreEvent.ConferenceInvite.handle() {
        val friend = keys[friendNumber] ?: return
        val kind = if (type == ToxConferenceType.AV) GroupKind.AUDIO_CONFERENCE else GroupKind.CONFERENCE
        // Conference invites have no title: one per friend at a time.
        val invite = GroupInvite(friend, "", cookie.hex(), now(), kind)
        store.addInvite(invite)
        invites = invites.filterNot { it.friend == friend && it.kind.conference } + invite
        publish()
        friends[friend]?.let { platform.notifyInvite(id, it, invite) }
    }

    private fun ToxCoreEvent.ConferenceMessage.handle() {
        val id = conferenceOf(conferenceNumber) ?: return
        // toxcore doesn't echo our own messages, but a relayed copy could come back.
        if (runCatching { tox.conferencePeerNumberIsOurs(conferenceNumber, peerNumber) }.getOrDefault(true)) return
        val peer =
            runCatching {
                Peer(
                    key = tox.conferencePeerGetPublicKey(conferenceNumber, peerNumber).toByteArray().hex(),
                    name = tox.conferencePeerGetName(conferenceNumber, peerNumber).decode(),
                    role = ToxGroupRole.USER,
                    status = ToxUserStatus.NONE,
                    self = false,
                )
            }.getOrNull() ?: return
        groupMessageArrived(id, peer, type, message, private = false)
    }

    /**
     * Something toxcore saves of a conference changed. The save must know who's in it: after a restart, they're
     * whom we rejoin through.
     */
    private fun conferenceChanged(number: ToxConferenceNumber) {
        unsaved = true
        conferenceOf(number)?.let(::refreshConference)
    }

    private fun ToxCoreEvent.GroupSelfJoin.handle() {
        val id = groupOf(groupNumber) ?: return
        groups[id]?.let { groups[id] = it.copy(problem = null) }
        // toxcore saves a group only once it's in, with the group's state: until now, the save lacked it.
        unsaved = true
        refreshGroup(id)
    }

    private fun ToxCoreEvent.GroupJoinFail.handle() {
        val id = groupOf(groupNumber) ?: return
        val problem =
            when (failType) {
                ToxGroupJoinFail.PEER_LIMIT -> "The group is full."
                ToxGroupJoinFail.INVALID_PASSWORD -> "The password is wrong."
                ToxGroupJoinFail.UNKNOWN -> "Couldn't join the group."
            }
        groups[id]?.let { groups[id] = it.copy(problem = problem) }
        publish()
    }

    /** Tox.Share's packets: files shared in the group. */
    private fun groupPacket(
        groupNumber: ToxGroupNumber,
        peer: ToxGroupPeerNumber,
        private: Boolean,
        data: ByteArray,
    ) {
        val id = groupOf(groupNumber) ?: return
        groupFiles.received(groupNumber.value, id, peer.value, private, data, autoAccept)
    }

    private fun sendGroupPacket(
        group: Int,
        peer: Int?,
        packet: Packet,
    ) {
        val bytes = packet.encode().toByteArray()
        runCatching {
            if (peer == null) {
                tox.groupSendCustomPacket(ToxGroupNumber(group), true, bytes)
            } else {
                tox.groupSendCustomPrivatePacket(ToxGroupNumber(group), ToxGroupPeerNumber(peer), packet.lossless, bytes)
            }
        }
    }

    /** A file a peer shared: in the chat like a message from them. Null if we ignore them. */
    private fun groupFileArrived(
        group: Int,
        number: Int,
        message: GroupMessage,
    ): GroupMessage? {
        val id = groupIds[ToxGroupNumber(group)] ?: return null
        val peer = peers[id]?.get(ToxGroupPeerNumber(number)) ?: return null
        if (peer.key in groups[id]?.ignored.orEmpty()) return null
        val stored = store.addGroupMessage(message.copy(peerKey = peer.key, peerName = peer.name))
        addToGroupChat(stored)
        return stored
    }

    /** A group file changed: progress or state. */
    private fun groupFileChanged(message: GroupMessage) {
        val file = message.file ?: return
        val shown = groupChat?.messages?.firstOrNull { it.id == message.id }?.file
        if (shown != null && shown.state == file.state && shown.name == file.name) {
            groupProgress = groupProgress + (message.id to file.done)
            progressChanged = true
            return
        }
        groupProgress = groupProgress - message.id
        groupChat?.let { open ->
            if (open.group ==
                message.group
            ) {
                groupChat = open.copy(messages = open.messages.map { if (it.id == message.id) message else it })
            }
        }
        groups[message.group]?.let { g -> if (g.last?.id == message.id) groups[message.group] = g.copy(last = message) }
        groups[message.group]?.let { recordGroupFile(message, it) }
        publish()
    }

    private fun ToxCoreEvent.GroupPeerJoin.handle() {
        val id = groupOf(groupNumber) ?: return
        groupFiles.joined(groupNumber.value, id)
        val peer = peer(id, groupNumber, peerNumber)
        // toxcore forgets whom we ignore: tell it again for each who comes.
        if (peer != null && peer.key in groups[id]?.ignored.orEmpty()) {
            runCatching { tox.groupSetIgnore(groupNumber, peerNumber, true) }
        }
        publishPeers(id)
    }

    private fun ToxCoreEvent.GroupPeerExit.handle() {
        val id = groupOf(groupNumber) ?: return
        if (exitType == ToxGroupExitType.SELF_DISCONNECTED) {
            peers[id]?.clear()
            refreshGroup(id)
            return
        }
        peers[id]?.remove(peerNumber)
        groupFiles.left(groupNumber.value, peerNumber.value)
        publishPeers(id)
    }

    private fun ToxCoreEvent.GroupPeerName.handle() = groupPeerChanged(groupNumber, peerNumber)

    private fun ToxCoreEvent.GroupPeerStatus.handle() = groupPeerChanged(groupNumber, peerNumber)

    private fun ToxCoreEvent.GroupModeration.handle() {
        val id = groupOf(groupNumber) ?: return
        // A kick also comes as the peer leaving; anything else changes a role, maybe ours.
        if (modType != ToxGroupModEvent.KICK) peer(id, groupNumber, targetPeerNumber)
        unsaved = true
        refreshGroup(id)
    }

    private fun ToxCoreEvent.GroupMessage.handle() = ngcMessageArrived(groupNumber, peerNumber, messageType, message, private = false)

    private fun ToxCoreEvent.GroupPrivateMessage.handle() = ngcMessageArrived(groupNumber, peerNumber, messageType, message, private = true)

    private fun ToxCoreEvent.GroupTopic.handle() = groupChanged(groupNumber)

    private fun ToxCoreEvent.GroupPrivacyState.handle() = groupChanged(groupNumber)

    private fun ToxCoreEvent.GroupPassword.handle() = groupChanged(groupNumber)

    private fun ToxCoreEvent.GroupPeerLimit.handle() = groupChanged(groupNumber)

    private fun ToxCoreEvent.GroupTopicLock.handle() = groupChanged(groupNumber)

    private fun ToxCoreEvent.GroupVoiceState.handle() = groupChanged(groupNumber)

    /** Something toxcore saves of a group changed. */
    private fun groupChanged(number: ToxGroupNumber) {
        unsaved = true
        groupOf(number)?.let(::refreshGroup)
    }

    private fun groupPeerChanged(
        number: ToxGroupNumber,
        peer: ToxGroupPeerNumber,
    ) {
        val id = groupOf(number) ?: return
        peer(id, number, peer)
        publishPeers(id)
    }

    private fun ngcMessageArrived(
        number: ToxGroupNumber,
        peerNumber: ToxGroupPeerNumber,
        type: ToxMessageType,
        message: ByteArray,
        private: Boolean,
    ) {
        val id = groupOf(number) ?: return
        val peer = peers[id]?.get(peerNumber) ?: peer(id, number, peerNumber) ?: return
        groupMessageArrived(id, peer, type, message, private)
    }

    /** Add a message to a group or conference chat, then count and notify it as the group's mute allows. */
    private fun groupMessageArrived(
        id: GroupId,
        peer: Peer,
        type: ToxMessageType,
        message: ByteArray,
        private: Boolean,
    ) {
        if (peer.key in groups[id]?.ignored.orEmpty()) return
        val stored =
            store.addGroupMessage(
                GroupMessage(
                    MessageId(0),
                    id,
                    peer.key,
                    peer.name,
                    false,
                    type == ToxMessageType.ACTION,
                    private,
                    message.decode(),
                    now(),
                    true,
                ),
            )
        groups[id]?.let { homeSide?.groupMessage(stored, it, profile.name) }
        val reading = visible && groupChat?.group == id
        groupChat?.let { if (it.group == id) groupChat = it.copy(messages = it.messages + stored) }
        val group = groups[id] ?: return
        val unread = if (reading) group.unread else group.unread + 1
        groups[id] = group.copy(last = stored, unread = unread)
        publish()
        if (reading) return
        store.setGroupUnread(id, unread)
        // A muted group may still notify of messages that mention us, or are for us alone.
        val name = profile.name
        val mentioned = private || (name.isNotBlank() && stored.text.contains(name, ignoreCase = true))
        val mute = group.mute
        if (!mute.on(now()) || (mute?.mentions == true && mentioned)) platform.notifyGroupMessage(this.id, groups[id]!!, stored)
    }

    private fun addToGroupChat(message: GroupMessage) {
        groupChat?.let { if (it.group == message.group) groupChat = it.copy(messages = it.messages + message) }
        groups[message.group]?.let { groups[message.group] = it.copy(last = message) }
        publish()
    }

    /** Whether the user sees [key]'s chat now. */
    private fun reading(key: FriendKey) = visible && chat?.friend == key

    /** A new message from a friend: in the chat, and counted and shown as a notification if the chat isn't open. */
    private fun received(message: Message) {
        val key = message.friend
        val reading = reading(key)
        chat?.let { if (it.friend == key) chat = it.copy(messages = it.messages + message) }
        val friend = friends[key] ?: return
        val unread = if (reading) friend.unread else friend.unread + 1
        if (!reading) store.setUnread(key, unread)
        updateFriend(key) { it.copy(last = message, unread = unread) }
        if (!reading) friends[key]?.takeIf { !it.mute.on(now()) }?.let { platform.notifyMessage(id, it, message) }
    }

    /** A call that ended goes in its chat; one we missed counts as unread. */
    private fun noteCall(
        call: Call,
        note: CallNote,
    ) {
        val message = store.addCall(call.friend, call.outgoing, note, now())
        val name = if (call.outgoing) profile.name else friends[call.friend]?.name.orEmpty()
        homeSide?.called(message, name, message.time - note.seconds * MILLIS)
        if (!call.outgoing && note.outcome == CallOutcome.MISSED) received(message) else addToChat(message)
    }

    private fun addToChat(message: Message) {
        chat?.let { if (it.friend == message.friend) chat = it.copy(messages = it.messages + message) }
        updateFriend(message.friend) { it.copy(last = message) }
    }

    /** Shows the stored state of a message wherever it's on screen. */
    private fun refresh(id: MessageId) {
        val message = store.messageById(id)
        fileEnded(message)
        chat?.let { open ->
            if (open.friend == message.friend) chat = open.copy(messages = open.messages.map { if (it.id == id) message else it })
        }
        updateFriend(message.friend) { friend -> friend.copy(last = friend.last?.let { if (it.id == id) message else it }) }
    }

    /** Hands a stored message to toxcore if the friend is online. If not, it goes when they come online. */
    private fun sendToTox(message: Message) {
        val number = numbers[message.friend] ?: return
        if (friends[message.friend]?.online != true) return
        val type = if (message.action) ToxMessageType.ACTION else ToxMessageType.NORMAL
        try {
            val id = tox.friendSendMessage(number, type, message.text.encodeToByteArray())
            receipts.getOrPut(message.friend) { HashMap() }[id] = message.id
            homeSide?.accepted(message)
        } catch (_: ToxFriendSendMessageException) {
            // Still undelivered in the store: sent again when the friend next comes online.
        }
    }

    // Files.

    /** Offers a stored file to its friend, if they're online. The same file id lets them go on where they stopped. */
    private fun offerFile(message: Message) {
        val file = message.file ?: return
        val number = numbers[message.friend] ?: return
        if (friends[message.friend]?.online != true) return
        try {
            val fileNumber =
                tox.fileSend(
                    number,
                    ToxFileKind.DATA,
                    file.size,
                    ToxFileId(store.fileId(message.id).unhex()),
                    file.name.encodeToByteArray(),
                )
            val transfer = Transfer(message.id, outgoing = true, file.file, file.size, file.done)
            transfer.channel = FileChannel.open(file.file.toPath(), StandardOpenOption.READ)
            transfers[TransferKey(message.friend, fileNumber)] = transfer
        } catch (_: ToxFileSendException) {
            // Offered again when the friend next comes online.
        }
    }

    private fun receiveFile(
        key: FriendKey,
        fileNumber: ToxFileNumber,
        size: Long,
        fileId: String,
        name: String,
    ) {
        // A file we already have part of comes again after a reconnection: it goes on where it stopped.
        val known = store.incomingFile(key, fileId)
        val message = known ?: store.addFile(key, false, name, size, fileId, File(File(files, randomHex(DIR_ID)), name), now())
        val file = message.file!!
        transfers[TransferKey(key, fileNumber)] = Transfer(message.id, outgoing = false, file.file, size, file.done)
        when {
            known == null -> {
                homeSide?.fileOffered(message, friends[key]?.name.orEmpty(), fileId)
                received(message)
                if (size <= autoAccept) startReceiving(key, fileNumber)
            }

            // A file we paused waits for us.
            file.state == FileState.ACTIVE -> {
                startReceiving(key, fileNumber)
            }
        }
    }

    private fun startReceiving(
        key: FriendKey,
        fileNumber: ToxFileNumber,
    ) {
        val transfer = transfers[TransferKey(key, fileNumber)] ?: return
        val number = numbers[key] ?: return
        transfer.file.parentFile.mkdirs()
        transfer.channel = FileChannel.open(transfer.file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        // What arrived before is in the file, so the friend sends only the rest.
        val have = minOf(transfer.done, transfer.file.length())
        try {
            if (have > 0) tox.fileSeek(number, fileNumber, have)
            transfer.done = have
            tox.fileControl(number, fileNumber, ToxFileControl.RESUME)
        } catch (_: ToxFileControlException) {
            // Gone already: the next offer starts it again.
        }
        transfer.message?.let {
            store.setFileState(it, FileState.ACTIVE, have)
            refresh(it)
        }
    }

    /** Ends a transfer for good: done, or cancelled by either side. */
    private fun finish(
        key: FriendKey,
        fileNumber: ToxFileNumber,
        state: FileState,
    ) {
        val transfer = transfers.remove(TransferKey(key, fileNumber)) ?: return
        transfer.close()
        val id = transfer.message
        if (id == null) {
            if (!transfer.outgoing) avatarArrived(key, transfer, state == FileState.DONE)
            return
        }
        if (state == FileState.CANCELLED && !transfer.outgoing) transfer.file.delete()
        store.setFileState(id, state, if (state == FileState.DONE) transfer.size else transfer.done)
        refresh(id)
    }

    /** Remembers how far [key]'s transfers got, for when they come back. */
    private fun stopTransfers(key: FriendKey) {
        val gone = transfers.filterKeys { it.friend == key }
        for ((transferKey, transfer) in gone) {
            transfers.remove(transferKey)
            transfer.close()
            transfer.message?.let { id -> store.setFileState(id, store.messageById(id).file!!.state, transfer.done) }
        }
        if (gone.isNotEmpty()) publish()
    }

    private fun liveTransfer(id: MessageId) = transfers.entries.firstOrNull { it.value.message == id }

    override fun sendFile(
        friend: FriendKey,
        picked: PickedFile,
        picture: Boolean,
    ) {
        val qoi = picture && friends[friend]?.picturesAsQoi == true
        scope.launch(Dispatchers.IO) {
            val dir = File(files, randomHex(DIR_ID))
            var file = File(dir, safeName(picked.name))
            dir.mkdirs()
            picked.open().use { input -> file.outputStream().use { input.copyTo(it) } }
            val pixels = if (qoi && file.extension.lowercase() != "qoi") platform.pixels(file) else null
            if (pixels != null) {
                val converted = File(dir, "${file.nameWithoutExtension}.qoi")
                converted.writeBytes(Qoi.encode(pixels))
                file.delete()
                file = converted
            }
            val name = file.name
            withContext(thread) {
                val fileId = randomHex(ToxCoreConstants.FILE_ID_LENGTH)
                val message = store.addFile(friend, true, name, file.length(), fileId, file, now())
                homeSide?.fileOffered(message, profile.name, fileId)
                addToChat(message)
                offerFile(message)
            }
        }
    }

    override fun acceptFile(message: Message) =
        on {
            val live = liveTransfer(message.id)
            if (live != null) {
                startReceiving(live.key.friend, live.key.file)
            } else {
                // The friend offers it again when they're back, and then it starts.
                store.setFileState(message.id, FileState.ACTIVE, 0)
                refresh(message.id)
            }
        }

    override fun pauseFile(message: Message) =
        on {
            val live = liveTransfer(message.id)
            val number = live?.let { numbers[it.key.friend] }
            if (live != null && number != null) {
                try {
                    tox.fileControl(number, live.key.file, ToxFileControl.PAUSE)
                } catch (_: ToxFileControlException) {
                    // Not moving yet, or gone: it's kept paused here all the same.
                }
            }
            store.setFileState(message.id, FileState.PAUSED, live?.value?.done ?: message.file?.done ?: 0)
            refresh(message.id)
        }

    override fun resumeFile(message: Message) =
        on {
            val live = liveTransfer(message.id)
            val number = live?.let { numbers[it.key.friend] }
            when {
                live != null && number != null && live.value.channel == null && !message.outgoing -> {
                    startReceiving(live.key.friend, live.key.file)
                }

                live != null && number != null -> {
                    try {
                        tox.fileControl(number, live.key.file, ToxFileControl.RESUME)
                    } catch (_: ToxFileControlException) {
                        // Gone: the next offer starts it again.
                    }
                    store.setFileState(message.id, FileState.ACTIVE, live.value.done)
                    refresh(message.id)
                }

                message.outgoing -> {
                    // Offer it again: the friend continues from where it stopped.
                    store.setFileState(message.id, FileState.OFFERED, message.file?.done ?: 0)
                    refresh(message.id)
                    offerFile(store.messageById(message.id))
                }

                else -> {
                    // Wait for the friend to offer it again on reconnecting.
                    store.setFileState(message.id, FileState.ACTIVE, message.file?.done ?: 0)
                    refresh(message.id)
                }
            }
        }

    override fun cancelFile(message: Message) =
        on {
            val live = liveTransfer(message.id)
            if (live != null) {
                numbers[live.key.friend]?.let {
                    try {
                        tox.fileControl(it, live.key.file, ToxFileControl.CANCEL)
                    } catch (_: ToxFileControlException) {
                        // Gone already.
                    }
                }
                finish(live.key.friend, live.key.file, FileState.CANCELLED)
            } else {
                if (!message.outgoing) message.file?.file?.delete()
                store.setFileState(message.id, FileState.CANCELLED, message.file?.done ?: 0)
                refresh(message.id)
            }
        }

    /** Tells the devices how a file ended. A complete file is a blob for them to fetch. */
    private fun fileEnded(message: Message) {
        val side = homeSide ?: return
        val file = message.file ?: return
        when (file.state) {
            FileState.CANCELLED -> {
                side.fileEnded(message, null)
            }

            FileState.DONE -> {
                if (!side.holding(message)) return
                scope.launch(Dispatchers.IO) {
                    val blob = BlobId(sha256(file.file))
                    withContext(thread) {
                        store.addBlob(blob, file.file)
                        side.fileEnded(message, blob)
                    }
                }
            }

            else -> {}
        }
    }

    /** Sends a file from a device to [friend] once the blob is here. */
    internal fun sendFileFor(
        event: EventId,
        device: PublicKey,
        friend: FriendKey,
        name: String,
        blob: BlobId,
    ) {
        waitingFiles.getOrPut(blob) { mutableListOf() }.add(DeviceFile(event, friend, name))
        fetchBlob(device, blob)
    }

    /** Sets the avatar from a device once the blob is here. */
    internal fun setAvatarFor(
        device: PublicKey,
        blob: BlobId?,
    ) {
        if (blob == null) {
            scope.launch { setAvatar(null) }
            return
        }
        waitingAvatar = blob
        fetchBlob(device, blob)
    }

    private fun fetchBlob(
        device: PublicKey,
        blob: BlobId,
    ) {
        val path = store.blobPath(blob)
        when {
            path != null && path.exists() -> blobFrom(blob, path)
            blobs.here(blob) -> blobFrom(blob, blobs.file(blob))
            else -> numbers[FriendKey(hexOf(device))]?.let { if (blobs.want(it, blob)) homeSide?.home?.wantBlob(device, blob) }
        }
    }

    private fun blobCame(
        blob: BlobId,
        ok: Boolean,
    ) {
        if (ok) {
            blobFrom(blob, blobs.file(blob))
            return
        }
        if (blobs.asked(blob)) return
        if (waitingAvatar == blob) waitingAvatar = null
        for (waiting in waitingFiles.remove(blob).orEmpty()) homeSide?.fileFailed(waiting.event, waiting.friend)
        for (waiting in waitingGroupFiles
            .remove(
                blob,
            ).orEmpty()) {
            groups[waiting.group]?.let { homeSide?.groupFileFailed(waiting.event, it) }
        }
    }

    /** Handles everything that waited for [blob] in [source]: files for friends, and our avatar. */
    private fun blobFrom(
        blob: BlobId,
        source: File,
    ) {
        if (waitingAvatar == blob) {
            waitingAvatar = null
            val bytes = source.readBytes()
            scope.launch { setAvatar(bytes) }
        }
        for (waiting in waitingGroupFiles.remove(blob).orEmpty()) {
            val file = File(File(files, randomHex(DIR_ID)), safeName(waiting.name))
            file.parentFile.mkdirs()
            Files.copy(source.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            store.addBlob(blob, file)
            scope.launch(Dispatchers.IO) {
                val info = GroupFiles.infoOf(file, file.name)
                withContext(thread) { shareGroupFile(waiting.group, file, info, waiting.event) }
            }
        }
        for (waiting in waitingFiles.remove(blob).orEmpty()) {
            val file = File(File(files, randomHex(DIR_ID)), safeName(waiting.name))
            file.parentFile.mkdirs()
            Files.copy(source.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            store.addBlob(blob, file)
            val message =
                store.addFile(
                    waiting.friend,
                    true,
                    file.name,
                    file.length(),
                    randomHex(ToxCoreConstants.FILE_ID_LENGTH),
                    file,
                    now(),
                )
            store.setMessageEvent(message.id, waiting.event)
            addToChat(message)
            offerFile(message)
        }
    }

    /** Sends a blob to a device on request: a file or an avatar. */
    private fun serveBlob(
        number: ToxFriendNumber,
        device: PublicKey,
        blob: BlobId,
    ) {
        val hex = blob.bytes.hex()
        val avatar =
            (listOfNotNull(profile.avatar) + friends.values.mapNotNull { it.avatar })
                .firstOrNull { it.hash.equals(hex, ignoreCase = true) }
                ?.file
        val file = (store.blobPath(blob) ?: avatar)?.takeIf { it.exists() }
        if (file == null || !blobs.serve(number, blob, file)) homeSide?.home?.noBlob(device, blob)
    }

    // Avatars.

    private fun sendAvatar(key: FriendKey) {
        val number = numbers[key] ?: return
        val avatar = profile.avatar
        try {
            if (avatar == null) {
                // No picture: tells the friend to drop the one they have.
                tox.fileSend(number, ToxFileKind.AVATAR, 0, ToxFileId(ByteArray(ToxCoreConstants.FILE_ID_LENGTH)), byteArrayOf())
                return
            }
            val size = avatar.file.length()
            val fileNumber = tox.fileSend(number, ToxFileKind.AVATAR, size, ToxFileId(avatar.hash.unhex()), AVATAR_NAME)
            val transfer = Transfer(null, outgoing = true, avatar.file, size, 0)
            transfer.channel = FileChannel.open(avatar.file.toPath(), StandardOpenOption.READ)
            transfers[TransferKey(key, fileNumber)] = transfer
        } catch (_: ToxFileSendException) {
            // Sent when the friend next comes online.
        }
    }

    private fun receiveAvatar(
        key: FriendKey,
        fileNumber: ToxFileNumber,
        size: Long,
        hash: String,
    ) {
        val number = numbers[key] ?: return
        val have = friends[key]?.avatar
        if (size == 0L || size > MAX_AVATAR_SIZE || have?.hash == hash) {
            if (size == 0L && have != null) {
                have.file.delete()
                store.setAvatarHash(key, "")
                updateFriend(key) { it.copy(avatar = null) }
            }
            try {
                tox.fileControl(number, fileNumber, ToxFileControl.CANCEL)
            } catch (_: ToxFileControlException) {
                // Gone already.
            }
            return
        }
        avatars.mkdirs()
        val temporary = File(avatars, "${key.hex}.tmp")
        val transfer = Transfer(null, outgoing = false, temporary, size, 0)
        transfer.channel =
            FileChannel.open(temporary.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
        transfers[TransferKey(key, fileNumber)] = transfer
        try {
            tox.fileControl(number, fileNumber, ToxFileControl.RESUME)
        } catch (_: ToxFileControlException) {
            transfers.remove(TransferKey(key, fileNumber))
            transfer.close()
        }
    }

    private fun avatarArrived(
        key: FriendKey,
        transfer: Transfer,
        complete: Boolean,
    ) {
        if (!complete || transfer.file.length() != transfer.size) {
            transfer.file.delete()
            return
        }
        val file = avatarFile(key)
        Files.move(transfer.file.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        // The hash of what came, not what the friend said it would be.
        val picture = picture(file) ?: return
        store.setAvatarHash(key, picture.hash)
        updateFriend(key) { it.copy(avatar = picture) }
    }

    override suspend fun setAvatar(image: ByteArray?): Boolean {
        val png = image?.let { withContext(Dispatchers.IO) { platform.avatarPng(it, AVATAR_PIXELS) } ?: return false }
        withContext(thread) {
            if (png == null) ownAvatar.delete() else writeAtomically(ownAvatar, png)
            profile = profile.copy(avatar = picture(ownAvatar))
            publish()
            friends.values.filter { it.online }.forEach { sendAvatar(it.key) }
        }
        return true
    }

    // Groups.

    /** Our name for groups: groups need one. */
    private fun groupSelfName() = profile.name.ifBlank { DEFAULT_GROUP_NAME }.encodeToByteArray()

    override suspend fun createGroup(
        name: String,
        private: Boolean,
    ): String? = withContext(thread) { foundGroup(name, private).exceptionOrNull()?.message }

    /** Starts a group, or fails with why. */
    internal fun foundGroup(
        name: String,
        private: Boolean,
    ): Result<GroupId> {
        val privacy = if (private) ToxGroupPrivacyState.PRIVATE else ToxGroupPrivacyState.PUBLIC
        return try {
            val number = tox.groupNew(privacy, name.encodeToByteArray(), groupSelfName())
            unsaved = true
            groupOf(number)?.let { Result.success(it) } ?: Result.failure(IllegalStateException("The group has no chat ID."))
        } catch (e: ToxGroupNewException) {
            Result.failure(IllegalStateException("Couldn't start the group: ${e.code}."))
        }
    }

    override suspend fun exportSave(password: String): ByteArray = withContext(thread) { toxFile(tox.savedata, password) }

    override suspend fun createConference(name: String): String? = withContext(thread) { foundConference(name).exceptionOrNull()?.message }

    /** Starts a conference, or fails with why. */
    internal fun foundConference(name: String): Result<GroupId> =
        try {
            val number = tox.conferenceNew()
            runCatching { tox.conferenceSetTitle(number, name.encodeToByteArray()) }
            unsaved = true
            conferenceOf(number)?.let { Result.success(it) } ?: Result.failure(IllegalStateException("The conference has no ID."))
        } catch (e: ToxConferenceNewException) {
            Result.failure(IllegalStateException("Couldn't start the conference: ${e.code}."))
        }

    override suspend fun joinGroup(
        chatId: String,
        password: String,
    ): String? =
        withContext(thread) {
            val bytes = chatId.trim().unhexOrNull()
            if (bytes == null || bytes.size != ToxCoreConstants.GROUP_CHAT_ID_SIZE) {
                return@withContext "A chat ID is ${ToxCoreConstants.GROUP_CHAT_ID_SIZE * 2} hex digits."
            }
            if (GroupId(bytes.hex()) in groups) return@withContext "You're in this group already."
            joinFor(bytes, password).exceptionOrNull()?.message
        }

    /** Joins a public group by chat ID, or fails with the reason. */
    internal fun joinFor(
        chatId: ByteArray,
        password: String,
    ): Result<GroupId> {
        groups[GroupId(chatId.hex())]?.let { return Result.success(it.id) }
        return try {
            val number = tox.groupJoin(ToxGroupChatId(chatId), groupSelfName(), password.encodeToByteArray())
            unsaved = true
            groupOf(number)?.let { Result.success(it) } ?: Result.failure(IllegalStateException("The group has no chat ID."))
        } catch (e: ToxGroupJoinException) {
            Result.failure(IllegalStateException("Couldn't join the group: ${e.code}."))
        }
    }

    override fun acceptInvite(invite: GroupInvite) =
        on {
            if (invite.kind == GroupKind.AUDIO_CONFERENCE) return@on
            joinInvite(invite, "")
        }

    /** Joins the chat of [invite] with [password], and drops the invite. Returns the chat, or null if Tox refused. */
    internal fun joinInvite(
        invite: GroupInvite,
        password: String,
    ): GroupId? {
        val friend = numbers[invite.friend] ?: return null
        val joined =
            try {
                when (invite.kind) {
                    GroupKind.GROUP -> {
                        groupOf(
                            tox.groupInviteAccept(friend, invite.data.unhex(), groupSelfName(), password.encodeToByteArray()),
                        )
                    }

                    GroupKind.CONFERENCE -> {
                        conferenceOf(tox.conferenceJoin(friend, invite.data.unhex()))
                    }

                    // Joining one takes toxav, which the binding lacks: the invite can only be declined.
                    GroupKind.AUDIO_CONFERENCE -> {
                        null
                    }
                }
            } catch (_: ToxGroupInviteAcceptException) {
                // Out of date: the friend can invite us again.
                null
            } catch (_: ToxConferenceJoinException) {
                // The same: conference invites last only while the friend's in it.
                null
            }
        if (joined != null) unsaved = true
        dropInvite(invite)
        return joined
    }

    override fun declineInvite(invite: GroupInvite) = on { dropInvite(invite) }

    internal fun dropInvite(invite: GroupInvite) {
        store.deleteInvite(invite)
        invites = invites - invite
        publish()
    }

    /** A device read [friend]'s chat. */
    internal fun readHere(friend: FriendKey) {
        platform.clearNotifications(id, friend)
        if (friends[friend]?.unread == 0) return
        store.setUnread(friend, 0)
        updateFriend(friend) { it.copy(unread = 0) }
    }

    /** A device read [group]'s chat. */
    internal fun readGroupHere(group: GroupId) {
        platform.clearGroupNotifications(id, group)
        val old = groups[group]?.takeIf { it.unread > 0 } ?: return
        store.setGroupUnread(group, 0)
        groups[group] = old.copy(unread = 0)
        publish()
    }

    override fun inviteFriend(
        group: GroupId,
        friend: FriendKey,
    ) = on {
        val friendNumber = numbers[friend] ?: return@on
        try {
            conferenceNumbers[group]?.let { tox.conferenceInvite(friendNumber, it) }
            groupNumbers[group]?.let { tox.groupInviteFriend(it, friendNumber) }
        } catch (_: ToxGroupInviteFriendException) {
            // Offline friends can't be invited: the page only offers online ones.
        } catch (_: ToxConferenceInviteException) {
            // The same for conferences.
        }
    }

    override fun mute(
        friend: FriendKey,
        mute: Mute?,
    ) = on {
        store.setFriendMute(friend, mute)
        updateFriend(friend) { it.copy(mute = mute) }
    }

    override fun muteGroup(
        group: GroupId,
        mute: Mute?,
    ) = on {
        val old = groups[group] ?: return@on
        store.setGroupMute(group, mute)
        groups[group] = old.copy(mute = mute)
        publish()
    }

    override fun setDraft(
        friend: FriendKey,
        draft: Draft,
    ) = on {
        if (friends[friend]?.draft == draft) return@on
        store.setFriendDraft(friend, draft)
        updateFriend(friend) { it.copy(draft = draft) }
    }

    override fun setGroupDraft(
        group: GroupId,
        draft: Draft,
    ) = on {
        val old = groups[group] ?: return@on
        if (old.draft == draft) return@on
        store.setGroupDraft(group, draft)
        groups[group] = old.copy(draft = draft)
        publish()
    }

    override suspend fun calls(limit: Int): List<Message> = withContext(thread) { store.calls(limit) }

    override fun leaveGroup(group: GroupId) =
        on {
            groupNumbers.remove(group)?.let {
                groupFiles.gone(it.value)
                runCatching { tox.groupLeave(it, byteArrayOf()) }
                groupIds.remove(it)
            }
            conferenceNumbers.remove(group)?.let {
                runCatching { tox.conferenceDelete(it) }
                conferenceIds.remove(it)
            }
            groups.remove(group)
            peers.remove(group)
            store.deleteGroup(group)
            if (groupChat?.group == group) groupChat = null
            unsaved = true
            publish()
        }

    override fun sendGroupMessage(
        group: GroupId,
        text: String,
        action: Boolean,
        to: Recipient?,
    ) = on { sendToGroup(group, text, action, to, null) }

    /** A device's message to a group: [event] is how the devices know it. */
    internal fun sendGroupFor(
        event: EventId,
        group: GroupId,
        text: String,
        action: Boolean,
        to: Recipient?,
    ) = sendToGroup(group, text, action, to, event)

    private fun sendToGroup(
        group: GroupId,
        text: String,
        action: Boolean,
        to: Recipient?,
        event: EventId?,
    ) {
        if (text.isBlank()) return
        val self = groups[group]?.peers?.firstOrNull { it.self }
        val type = if (action) ToxMessageType.ACTION else ToxMessageType.NORMAL
        val conference = conferenceNumbers[group]
        val number = groupNumbers[group]
        if (conference == null && number == null) return

        /** Whether toxcore took [bytes]. */
        fun send(bytes: ByteArray): Boolean =
            try {
                when {
                    conference != null -> tox.conferenceSendMessage(conference, type, bytes)
                    number == null -> return false
                    to != null -> tox.groupSendPrivateMessage(number, peerNumber(group, to.key) ?: return false, type, bytes)
                    else -> tox.groupSendMessage(number, type, bytes)
                }
                true
            } catch (_: ToxConferenceSendMessageException) {
                false
            } catch (_: ToxGroupSendPrivateMessageException) {
                false
            } catch (_: ToxGroupSendMessageException) {
                false
            }

        val limit = if (conference != null) ToxCoreConstants.MAX_MESSAGE_LENGTH else ToxCoreConstants.GROUP_MAX_MESSAGE_LENGTH
        for (part in splitMessage(text, limit)) {
            val sent = send(part.encodeToByteArray())
            val message =
                GroupMessage(
                    MessageId(0),
                    group,
                    self?.key ?: "",
                    self?.name ?: profile.name,
                    true,
                    action,
                    to != null,
                    part,
                    now(),
                    sent,
                    to,
                )
            val stored = store.addGroupMessage(message)
            val side = homeSide
            val shown = groups[group]
            if (side != null && shown != null) {
                val graph = side.graphOf(shown)
                if (event != null && graph != null) side.groupSent(event, stored, graph) else side.groupMessage(stored, shown, profile.name)
            }
            addToGroupChat(stored)
        }
    }

    override fun sendGroupFile(
        group: GroupId,
        picked: PickedFile,
    ) {
        scope.launch(Dispatchers.IO) {
            val file = File(File(files, randomHex(DIR_ID)), safeName(picked.name))
            file.parentFile.mkdirs()
            picked.open().use { input -> file.outputStream().use { input.copyTo(it) } }
            val info = GroupFiles.infoOf(file, file.name)
            withContext(thread) { shareGroupFile(group, file, info, null) }
        }
    }

    /** Shares [file] in [group] from us. For a file from a device, [event] is the File event. */
    private fun shareGroupFile(
        group: GroupId,
        file: File,
        info: Info,
        event: EventId?,
    ) {
        val number = groupNumbers[group] ?: return
        val self = groups[group]?.peers?.firstOrNull { it.self }
        val message =
            GroupMessage(
                MessageId(0),
                group,
                self?.key ?: "",
                self?.name ?: profile.name,
                true,
                false,
                false,
                "",
                now(),
                true,
                file = FileTransfer(file.name, file.length(), FileState.DONE, file.length(), file),
            )
        val stored = store.addGroupMessage(message)
        groupFiles.share(number.value, group, stored, info)
        event?.let { store.setGroupMessageEvent(stored.id, it) }
        groups[group]?.let { recordGroupFile(stored, it) }
        addToGroupChat(stored)
    }

    /** Tells the devices about a group file: that it's there, and how it ended. One that came whole is a blob. */
    private fun recordGroupFile(
        message: GroupMessage,
        group: Group,
    ) {
        val side = homeSide ?: return
        side.groupFile(message, group)
        val file = message.file ?: return
        when (file.state) {
            FileState.CANCELLED -> {
                side.groupFileEnded(message, group, null)
            }

            FileState.DONE -> {
                if (!side.holdingGroupFile(message)) return
                scope.launch(Dispatchers.IO) {
                    val blob = BlobId(sha256(file.file))
                    withContext(thread) {
                        store.addBlob(blob, file.file)
                        groups[message.group]?.let { side.groupFileEnded(message, it, blob) }
                    }
                }
            }

            else -> {}
        }
    }

    /** Shares a file from a device in [group] once the blob is here. */
    internal fun shareFileFor(
        event: EventId,
        device: PublicKey,
        group: GroupId,
        name: String,
        blob: BlobId,
    ) {
        val waiting = waitingGroupFiles.getOrPut(blob) { mutableListOf() }
        if (waiting.none { it.event == event }) waiting.add(DeviceGroupFile(event, group, name))
        fetchBlob(device, blob)
    }

    override fun acceptGroupFile(message: GroupMessage) =
        on { groupNumbers[message.group]?.let { groupFiles.accept(it.value, message.group, message) } }

    override fun cancelGroupFile(message: GroupMessage) =
        on { groupNumbers[message.group]?.let { groupFiles.cancel(it.value, message.group, message) } }

    override fun setIgnored(
        group: GroupId,
        peer: String,
        ignored: Boolean,
    ) = on {
        val old = groups[group] ?: return@on
        store.setIgnored(group, peer, ignored)
        groups[group] = old.copy(ignored = if (ignored) old.ignored + peer else old.ignored - peer)
        val number = groupNumbers[group]
        val peerNumber = peerNumber(group, peer)
        if (number != null && peerNumber != null) runCatching { tox.groupSetIgnore(number, peerNumber, ignored) }
        publish()
    }

    override fun setHideAfterZero(
        friend: FriendKey,
        hide: Boolean,
    ) = on {
        store.setHideAfterZero(friend, hide)
        updateFriend(friend) { it.copy(hideAfterZero = hide) }
    }

    override fun setPicturesAsQoi(
        friend: FriendKey,
        qoi: Boolean,
    ) = on {
        store.setPicturesAsQoi(friend, qoi)
        updateFriend(friend) { it.copy(picturesAsQoi = qoi) }
    }

    override fun setAutoAccept(bytes: Long) =
        on {
            store.setAutoAccept(bytes)
            autoAccept = bytes
            publish()
        }

    override fun setRelayBot(
        group: GroupId,
        bot: String?,
    ) = on {
        val old = groups[group] ?: return@on
        store.setRelayBot(group, bot)
        groups[group] = old.copy(relayBot = bot)
        publish()
    }

    override suspend fun groupHistory(
        group: GroupId,
        limit: Int,
    ): List<GroupMessage> = withContext(thread) { store.groupMessages(group, null, limit) }

    override fun setNickname(
        friend: FriendKey,
        nickname: String,
    ) = on {
        store.setNickname(friend, nickname)
        updateFriend(friend) { it.copy(nickname = nickname) }
    }

    /** Runs a group setting and shows the result; toxcore says why if it's not allowed. */
    private fun groupSetting(
        group: GroupId,
        set: (ToxGroupNumber) -> Unit,
    ) = on {
        val number = groupNumbers[group] ?: return@on
        runCatching { set(number) }
        unsaved = true
        refreshGroup(group)
    }

    override fun setTopic(
        group: GroupId,
        topic: String,
    ) = groupSetting(group) { tox.groupSetTopic(it, topic.encodeToByteArray()) }

    override fun setGroupPrivacy(
        group: GroupId,
        private: Boolean,
    ) = groupSetting(group) { tox.groupSetPrivacyState(it, if (private) ToxGroupPrivacyState.PRIVATE else ToxGroupPrivacyState.PUBLIC) }

    override fun setGroupPassword(
        group: GroupId,
        password: String,
    ) = groupSetting(group) { tox.groupSetPassword(it, password.encodeToByteArray()) }

    override fun setPeerLimit(
        group: GroupId,
        limit: Int,
    ) = groupSetting(group) { tox.groupSetPeerLimit(it, limit) }

    override fun setTopicLock(
        group: GroupId,
        locked: Boolean,
    ) = groupSetting(group) { tox.groupSetTopicLock(it, if (locked) ToxGroupTopicLock.ENABLED else ToxGroupTopicLock.DISABLED) }

    private fun peerNumber(
        group: GroupId,
        key: String,
    ) = peers[group]?.entries?.firstOrNull { it.value.key == key }?.key

    override fun setRole(
        group: GroupId,
        peer: String,
        role: ToxGroupRole,
    ) = groupSetting(group) { number -> peerNumber(group, peer)?.let { tox.groupSetRole(number, it, role) } }

    override fun kick(
        group: GroupId,
        peer: String,
    ) = groupSetting(group) { number -> peerNumber(group, peer)?.let { tox.groupKickPeer(number, it) } }

    override fun openGroup(group: GroupId?) =
        on {
            groupChat =
                group?.let {
                    val messages = store.groupMessages(it, null, PAGE)
                    GroupChat(it, messages, hasOlder = messages.size == PAGE)
                }
            markRead()
            publish()
        }

    override fun loadOlderGroupMessages() =
        on {
            val open = groupChat ?: return@on
            val older = store.groupMessages(open.group, open.messages.firstOrNull()?.id, PAGE)
            groupChat = open.copy(messages = older + open.messages, hasOlder = older.size == PAGE)
            publish()
        }

    private fun on(block: () -> Unit) {
        scope.launch { block() }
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
    ) = on { sendText(friend, text, action, null) }

    /** A device's message to a friend: [event] is how the devices know it. */
    internal fun sendFor(
        event: EventId,
        friend: FriendKey,
        text: String,
        action: Boolean,
    ) = sendText(friend, text, action, event)

    private fun sendText(
        friend: FriendKey,
        text: String,
        action: Boolean,
        event: EventId?,
    ) {
        if (text.isBlank()) return
        for (part in splitMessage(text)) {
            val message = store.addMessage(friend, outgoing = true, action, part, now(), delivered = false)
            if (event == null) homeSide?.wrote(message, profile.name) else store.setMessageEvent(message.id, event)
            addToChat(message)
            sendToTox(message)
        }
    }

    override suspend fun addFriend(
        id: String,
        message: String,
    ): String? =
        withContext(thread) {
            val bytes = id.trim().removePrefix("tox:").unhexOrNull()
            if (bytes == null ||
                bytes.size != ToxCoreConstants.ADDRESS_SIZE
            ) {
                return@withContext "A Tox ID is ${ToxCoreConstants.ADDRESS_SIZE * 2} hex digits."
            }
            try {
                val number = tox.friendAdd(ToxAddress(bytes), message.ifEmpty { DEFAULT_REQUEST }.encodeToByteArray())
                addFriendNumber(number)
                null
            } catch (e: ToxFriendAddException) {
                when (e.code) {
                    ToxFriendAddException.Code.OWN_KEY -> "That's your own Tox ID."
                    ToxFriendAddException.Code.ALREADY_SENT -> "You've already added this friend."
                    ToxFriendAddException.Code.BAD_CHECKSUM -> "That Tox ID has a typo in it."
                    ToxFriendAddException.Code.SET_NEW_NOSPAM -> "Your friend has a new Tox ID now: sent again."
                    ToxFriendAddException.Code.TOO_LONG -> "The message is too long."
                    else -> "Couldn't add the friend: ${e.code}."
                }
            }
        }

    /** Add a friend for a device. A request goes out if the device gave the nospam. */
    internal fun addFriendFor(
        pk: PublicKey,
        nospam: UInt?,
        message: String,
    ) {
        val number =
            try {
                if (nospam == null) {
                    tox.friendAddNorequest(ToxPublicKey(pk.bytes.toByteArray()))
                } else {
                    tox.friendAdd(ToxAddress(address(pk, nospam)), message.ifEmpty { DEFAULT_REQUEST }.encodeToByteArray())
                }
            } catch (_: ToxFriendAddException) {
                return
            }
        addFriendNumber(number)
    }

    private fun addFriendNumber(number: ToxFriendNumber) {
        val key = FriendKey(tox.friendGetPublicKey(number).toByteArray().hex())
        store.addFriend(key)
        numbers[key] = number
        keys[number] = key
        friends[key] = newFriend(key, StoredFriend("", "", 0))
        unsaved = true
        publish()
    }

    override fun accept(request: FriendRequest) =
        on {
            val key = ToxPublicKey(request.key.hex.unhex())
            val number =
                try {
                    tox.friendAddNorequest(key)
                } catch (e: ToxFriendAddException) {
                    // Already a friend: accepting again just clears the request.
                    if (e.code != ToxFriendAddException.Code.ALREADY_SENT) throw e
                    tox.friendByPublicKey(key)
                }
            if (number !in keys) addFriendNumber(number)
            decline(request.key)
        }

    override fun decline(request: FriendRequest) = on { decline(request.key) }

    private fun decline(key: FriendKey) {
        store.deleteRequest(key)
        requests = requests.filter { it.key != key }
        publish()
    }

    override fun delete(friend: FriendKey) =
        on {
            if (calls.call?.friend == friend) calls.hangUp()
            stopTransfers(friend)
            numbers.remove(friend)?.let {
                tox.friendDelete(it)
                keys.remove(it)
            }
            friends
                .remove(friend)
                ?.avatar
                ?.file
                ?.delete()
            receipts.remove(friend)
            store.files(friend).forEach { it.parentFile.deleteRecursively() }
            store.deleteFriend(friend)
            if (chat?.friend == friend) chat = null
            unsaved = true
            publish()
        }

    override fun setName(name: String) =
        on {
            tox.setName(name.encodeToByteArray())
            profile = profile.copy(name = name)
            groupNumbers.values.forEach { runCatching { tox.groupSelfSetName(it, groupSelfName()) } }
            unsaved = true
            publish()
        }

    override fun setStatusMessage(message: String) =
        on {
            tox.setStatusMessage(message.encodeToByteArray())
            profile = profile.copy(statusMessage = message)
            unsaved = true
            publish()
        }

    override fun setStatus(status: ToxUserStatus) =
        on {
            tox.setStatus(status)
            profile = profile.copy(status = status)
            unsaved = true
            publish()
        }

    override fun open(friend: FriendKey?) =
        on {
            chat =
                friend?.let {
                    val messages = store.messages(it, null, PAGE)
                    Chat(it, messages, hasOlder = messages.size == PAGE)
                }
            markRead()
            publish()
        }

    override fun loadOlder() =
        on {
            val open = chat ?: return@on
            val older = store.messages(open.friend, open.messages.firstOrNull()?.id, PAGE)
            chat = open.copy(messages = older + open.messages, hasOlder = older.size == PAGE)
            publish()
        }

    override fun setVisible(visible: Boolean) =
        on {
            this.visible = visible
            markRead()
            publish()
        }

    private fun markRead() {
        if (!visible) return
        groupChat?.group?.let { id ->
            platform.clearGroupNotifications(this.id, id)
            groups[id]?.let { if (it.unread > 0) groups[id] = it.copy(unread = 0) }
            store.setGroupUnread(id, 0)
        }
        val key = chat?.friend ?: return
        platform.clearNotifications(id, key)
        if (friends[key]?.unread == 0) return
        store.setUnread(key, 0)
        friends[key]?.let { friends[key] = it.copy(unread = 0) }
    }

    override fun setTyping(
        friend: FriendKey,
        typing: Boolean,
    ) = on {
        val number = numbers[friend] ?: return@on
        if (friends[friend]?.online == true) tox.setTyping(number, typing)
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

        /** Tox.Share wants a tick every few milliseconds while files move, and once a second otherwise. */
        const val SHARE_TICK_MS = 1000L
        const val MILLIS = 1000L
        const val DEFAULT_REQUEST = "Hi, I'd like to add you as a friend."
        const val DEFAULT_GROUP_NAME = "Tox user"

        /** Bytes of randomness in the name of each file's directory. */
        const val DIR_ID = 8

        /** Our picture's width and height: enough for the largest place it's shown. */
        const val AVATAR_PIXELS = 256

        /** Friends' pictures bigger than this aren't taken. */
        const val MAX_AVATAR_SIZE = 1L shl 20
        val AVATAR_NAME = "avatar.png".encodeToByteArray()
    }
}

/** toxcore's options for [settings], starting from [savedata]. */
internal fun toxOptions(
    settings: Settings,
    savedata: SavedataOptions.Type,
) = ToxOptions(
    ipv6Enabled = settings.ipv6,
    // UDP would go around the proxy.
    udpEnabled = settings.udp && settings.proxy == null,
    localDiscoveryEnabled = settings.localDiscovery,
    proxy =
        settings.proxy?.let {
            when (it.kind) {
                ProxyKind.SOCKS5 -> ProxyOptions.Socks5(it.host, ToxPort(it.port))
                ProxyKind.HTTP -> ProxyOptions.Http(it.host, ToxPort(it.port))
            }
        } ?: ProxyOptions.None,
    savedata = savedata,
    // Like toxic: a group we founded keeps its founder key across restarts this way.
    experimentalGroupsPersistence = true,
)

/** Asks nodes for the network: [settings]' own and a few of [nodes]. */
internal fun bootstrap(
    tox: ToxCoreImpl,
    settings: Settings,
    nodes: List<Node>,
) {
    // Try the user's own nodes every time, plus a few built-in ones.
    for (node in settings.ownNodes + nodes.shuffled().take(BOOTSTRAP_NODES)) {
        val key = ToxDhtId(node.key.unhex())
        try {
            tox.bootstrap(node.host, ToxPort(node.port), key)
            for (port in node.tcpPorts) tox.addTcpRelay(node.host, ToxPort(port), key)
        } catch (_: ToxBootstrapException) {
            // The next round tries other nodes.
        }
    }
}

private const val BOOTSTRAP_NODES = 4

private val random = SecureRandom()

/** A Tox ID: the key, the nospam, then the checksum, two bytes that XOR the others in pairs. */
internal fun address(
    pk: PublicKey,
    nospam: UInt,
): ByteArray {
    val bytes = pk.bytes.toByteArray() + ByteArray(4) { (nospam shr (24 - 8 * it)).toByte() }
    val check = ByteArray(2)
    for (i in bytes.indices) check[i % 2] = (check[i % 2].toInt() xor bytes[i].toInt()).toByte()
    return bytes + check
}

internal fun randomHex(bytes: Int) = ByteArray(bytes).also(random::nextBytes).hex()

internal fun now() = System.currentTimeMillis()

internal fun writeAtomically(
    file: File,
    bytes: ByteArray,
) {
    val temporary = File(file.parentFile, "${file.name}.tmp")
    temporary.writeBytes(bytes)
    Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
}

/** A friend's file name, without anything that would put it in another directory. */
internal fun safeName(name: String): String =
    name
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .filterNot { it.isISOControl() }
        .trim()
        .trimStart('.')
        .take(MAX_FILE_NAME)
        .ifEmpty { "file" }

/** Longer names are cut: file systems allow 255 bytes. */
private const val MAX_FILE_NAME = 120

internal fun ByteArray.decode() = decodeToString()

internal fun ByteArray.hex() = joinToString("") { "%02X".format(it) }

internal fun String.unhex(): ByteArray = unhexOrNull() ?: error("not hex: $this")

internal fun String.unhexOrNull(): ByteArray? {
    if (length % 2 != 0) return null
    return ByteArray(length / 2) { i -> (substring(2 * i, 2 * i + 2).toIntOrNull(HEX) ?: return null).toByte() }
}

private const val HEX = 16

/** Splits text into messages toxcore takes, at a space or line end where it can, never inside a character. */
internal fun splitMessage(
    text: String,
    max: Int = ToxCoreConstants.MAX_MESSAGE_LENGTH,
): List<String> {
    val parts = mutableListOf<String>()
    var rest = text
    while (rest.encodeToByteArray().size > max) {
        var end = 0
        var bytes = 0
        while (end < rest.length) {
            val codePoint = rest.codePointAt(end)
            val size = String(Character.toChars(codePoint)).encodeToByteArray().size
            if (bytes + size > max) break
            bytes += size
            end += Character.charCount(codePoint)
        }
        val space = rest.lastIndexOfAny(charArrayOf(' ', '\n'), end - 1)
        val cut = if (space > end / 2) space + 1 else end
        parts += rest.substring(0, cut)
        rest = rest.substring(cut)
    }
    parts += rest
    return parts
}
