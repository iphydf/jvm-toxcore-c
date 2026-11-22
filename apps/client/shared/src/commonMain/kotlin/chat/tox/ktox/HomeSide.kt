package chat.tox.ktox

import chat.tox.sync.BlobId
import chat.tox.sync.Bytes
import chat.tox.sync.CallState
import chat.tox.sync.ChatId
import chat.tox.sync.ChatKind
import chat.tox.sync.Connection
import chat.tox.sync.Content
import chat.tox.sync.DeviceInfo
import chat.tox.sync.Event
import chat.tox.sync.EventId
import chat.tox.sync.GraphId
import chat.tox.sync.Kept
import chat.tox.sync.MessageKind
import chat.tox.sync.PictureEncoding
import chat.tox.sync.Privacy
import chat.tox.sync.PublicKey
import chat.tox.sync.ReadMark
import chat.tox.sync.Scope
import chat.tox.sync.Setting
import chat.tox.sync.Subject
import chat.tox.sync.Value
import im.tox.tox4j.core.enums.ToxConnection
import im.tox.tox4j.core.enums.ToxGroupPrivacyState
import im.tox.tox4j.core.enums.ToxUserStatus

/** The client for [HomeSide]: a [ToxClient], or a stand-in in tests. */
internal interface HomeClient : Client {
    fun addFriendFor(
        pk: PublicKey,
        nospam: UInt?,
        message: String,
    )

    fun dropInvite(invite: GroupInvite)

    /** Show the devices again after a device described itself. */
    fun devicesChanged()

    fun foundConference(name: String): Result<GroupId>

    fun foundGroup(
        name: String,
        private: Boolean,
    ): Result<GroupId>

    fun joinFor(
        chatId: GroupId,
        password: String,
    ): Result<GroupId>

    fun joinInvite(
        invite: GroupInvite,
        password: String,
    ): GroupId?

    fun readGroupHere(group: GroupId)

    fun readHere(friend: FriendKey)

    fun sendFileFor(
        event: EventId,
        device: PublicKey,
        friend: FriendKey,
        name: String,
        blob: BlobId,
    )

    fun sendFor(
        event: EventId,
        friend: FriendKey,
        text: String,
        action: Boolean,
    )

    fun sendGroupFor(
        event: EventId,
        group: GroupId,
        text: String,
        action: Boolean,
        to: Recipient?,
    )

    fun setAvatarFor(
        device: PublicKey,
        blob: BlobId?,
    )

    fun shareFileFor(
        event: EventId,
        device: PublicKey,
        group: GroupId,
        name: String,
        blob: BlobId,
    )
}

/**
 * The home part of a [ToxClient]. It writes Tox activity as events, and carries out the events of the devices. Facts
 * come from the published client state. The client records each message here when it stores the message. This runs on
 * the Tox thread.
 */
internal class HomeSide(
    private val client: HomeClient,
    private val store: Store,
    val home: Home,
    /** Self-description of this device. */
    private val info: () -> DeviceInfo,
) {
    private val account = home.account

    /** Newest incoming message rank and ID per chat. We use this for read marks. */
    private val latest = HashMap<GraphId, Pair<ULong, EventId>>()

    init {
        for (graph in home.index.graphs) store.newestToUs(graph)?.let { latest[graph] = it.event.rank to it.id }
    }

    /** We track completed files until blob computation finishes. */
    private val holding = HashSet<MessageId>()
    private val holdingGroup = HashSet<GroupMessageId>()

    fun graphOf(group: Group) = GraphId.chat(chatOf(group))

    fun friendGraph(key: FriendKey) = GraphId.friend(account, key.pk)

    private fun chatOf(group: Group) = chatOf(group.id, group.kind)

    private fun write(
        graph: GraphId,
        content: Content,
        time: Long = now(),
    ) = home.write(graph, content, time)

    private fun hasMark(
        event: EventId,
        kind: Class<out Content>,
    ) = store.eventsAbout(listOf(event)).any { kind.isInstance(it.event.content) }

    // Facts.

    /** Write the facts that the client shows but the account events lack. */
    fun reconcile(state: ClientState) {
        val connected = state.groups.filter { it.connected }
        for (group in connected.filter { it.id !in inGroups }) {
            val graph = graphOf(group)
            taken(store.unsentGroupEvents(graph).filter { it.event.author != account }.map { it.id to it.event }, state)
        }
        inGroups = connected.map { it.id }.toSet()
        val facts = home.state.facts

        fun fact(
            subject: Subject,
            value: Value,
        ) {
            if (value !in facts.of(subject)) write(home.graph, Content.Fact(subject, value))
        }
        val profile = state.profile
        fact(Subject.Account, Value.Name(profile.name))
        fact(Subject.Account, Value.StatusMessage(profile.statusMessage))
        fact(Subject.Account, Value.Status(syncStatus(profile.status)))
        profile.address.unhexOrNull()?.let { fact(Subject.Account, Value.Address(Bytes.of(it))) }
        avatar(Subject.Account, profile.avatar)
        val info = info()
        if (home.state.deviceInfos[account] != info) {
            write(home.graph, Content.DeviceInfo(account, info.app, info.host, info.os, info.accounts))
            client.devicesChanged()
        }

        val friends = state.friends.map { it.key.pk to it }
        for ((pk, f) in friends) {
            if (home.state.friends[pk]?.wanted != true) write(home.graph, Content.WantFriend(pk, null, null))
            val subject = Subject.Friend(pk)
            if (f.name.isNotEmpty()) fact(subject, Value.Name(f.name))
            if (f.statusMessage.isNotEmpty() ||
                facts.of(subject).any { it is Value.StatusMessage }
            ) {
                fact(subject, Value.StatusMessage(f.statusMessage))
            }
            avatar(subject, f.avatar)
            val graph = GraphId.friend(account, pk)
            // Friend chats have no mentions.
            setting(graph, MUTE_KIND, f.mute?.let { Setting.Mute(it.until?.toULong(), true) }) { old, new ->
                (old as? Setting.Mute)?.until == (new as? Setting.Mute)?.until
            }
            setting(graph, PICTURES_KIND, if (f.picturesAsQoi) Setting.PictureFormat(PictureEncoding.QOI) else null)
        }
        val requests = state.requests.map { it.key.pk to it }
        for ((pk, r) in requests) {
            val f = home.state.friends[pk]
            if (f == null || (!f.wanted && f.request != r.message)) write(home.graph, Content.FriendRequest(pk, r.message))
        }
        // Unwant deleted friends and declined friend requests absent locally.
        val here = (friends.map { it.first } + requests.map { it.first }).toSet()
        for ((pk, f) in home.state.friends.toList()) {
            if ((f.wanted || f.request != null) && pk !in here && !home.isDevice(pk) && pk != account) {
                write(home.graph, Content.UnwantFriend(pk))
            }
        }

        val chats = state.groups.map { chatOf(it) to it }
        for ((chat, g) in chats) {
            val subject = Subject.Chat(chat)
            fact(subject, Value.Joined(true))
            if (g.name.isNotEmpty()) fact(subject, Value.Name(g.name))
            if (g.kind == GroupKind.GROUP) {
                if (g.topic.isNotEmpty()) fact(subject, Value.Topic(g.topic))
                if (g.connected) {
                    fact(subject, Value.RoleValue(syncRole(g.selfRole)))
                    fact(subject, Value.PrivacyValue(if (g.privacy == ToxGroupPrivacyState.PRIVATE) Privacy.PRIVATE else Privacy.PUBLIC))
                    fact(subject, Value.Password(g.password))
                    fact(subject, Value.PeerLimit(g.peerLimit.toUInt()))
                    fact(subject, Value.TopicLock(g.topicLocked))
                    g.peers.firstOrNull { it.self }?.let { fact(subject, Value.SelfKey(it.key.pk)) }
                }
            }
            val graph = GraphId.chat(chat)
            setting(graph, MUTE_KIND, g.mute?.let { Setting.Mute(it.until?.toULong(), it.mentions) })
            val bot = home.state.relayBots[chat]
            val wanted = g.relayBot?.pk
            if (wanted != null && wanted != bot) write(home.graph, Content.RelayBot(chat, wanted, true))
            if (wanted == null && bot != null) write(home.graph, Content.RelayBot(chat, bot, false))
        }
        for (chat in home.state.joinedChats) if (chat !in chats.map { it.first }) fact(Subject.Chat(chat), Value.Joined(false))

        for (invite in state.invites) {
            val pk = invite.friend.pk
            val data = invite.data.unhexOrNull()?.let { Bytes.of(it) } ?: continue
            if (inviteOf(pk, data) == null) {
                write(
                    home.graph,
                    Content.ChatInvite(
                        pk,
                        if (invite.kind ==
                            GroupKind.GROUP
                        ) {
                            ChatKind.GROUP
                        } else {
                            ChatKind.CONFERENCE
                        },
                        invite.name,
                        data,
                    ),
                )
            }
        }

        // Broadcast read marks for chats read here via SessionMessage.Read.
        val unread =
            friends.associate { (pk, f) -> GraphId.friend(account, pk) to f.unread } +
                chats.associate { (c, g) -> GraphId.chat(c) to g.unread }
        val readMarks = mutableListOf<ReadMark>()
        for ((graph, n) in unread) {
            if (n != 0) continue
            val (rank, i) = latest[graph] ?: continue
            val read = home.readRank(graph)
            if (read == null || read < rank) readMarks.add(ReadMark(graph, rank, i))
        }
        if (readMarks.isNotEmpty()) home.markRead(readMarks)

        home.setLive(liveOf(state, friends, chats))
    }

    /** Write an account or friend avatar blob. Write `null` if no picture exists. */
    private fun avatar(
        subject: Subject,
        picture: Picture?,
    ) {
        val blob = picture?.hash?.unhexOrNull()?.let { BlobId(Bytes.of(it)) }
        val had =
            home.state.facts
                .of(subject)
                .filterIsInstance<Value.Avatar>()
                .firstOrNull()
        if (blob == null && had?.blob == null) return
        if (had?.blob != blob) write(home.graph, Content.Fact(subject, Value.Avatar(blob)))
    }

    /** Write a conversation setting unless the account has it already. A `null` [new] clears the setting. */
    private fun setting(
        graph: GraphId,
        kind: ULong,
        new: Setting?,
        same: (Setting?, Setting?) -> Boolean = { a, b -> a == b },
    ) {
        val scope = Scope.Conversation(graph)
        val old = home.state.settings[scope]?.get(kind)
        if (same(old?.value, new)) return
        val content =
            if (new ==
                null
            ) {
                Content.ClearSetting(scope, kind.toUInt())
            } else {
                Content.SettingContent(scope, old?.with(new) ?: Kept(new))
            }
        write(home.graph, content)
    }

    private fun inviteOf(
        from: PublicKey,
        data: Bytes,
    ) = home.state.invites.entries
        .firstOrNull { it.value.from == from && it.value.data == data }
        ?.key

    /** Get the live facts for the devices in session. */
    private fun liveOf(
        state: ClientState,
        friends: List<Pair<PublicKey, Friend>>,
        chats: List<Pair<ChatId, Group>>,
    ): List<Pair<Subject, Value>> =
        buildList {
            add(Subject.Account to Value.ConnectionValue(syncConnection(state.profile.connection)))
            // We relay calls for devices.
            add(Subject.Account to Value.CallRelay(true))
            // The call rings until it's answered here or on a device.
            state.call?.let { call ->
                val pk = call.friend.pk
                val ringing = !call.outgoing && call.ringing
                add(Subject.Friend(pk) to Value.Call(if (ringing) CallState.Ringing(call.friendVideo) else CallState.Answered))
            }
            for ((pk, f) in friends) {
                val subject = Subject.Friend(pk)
                if (!f.online) {
                    f.lastOnline?.let { add(subject to Value.LastOnline(it.toULong())) }
                    continue
                }
                add(subject to Value.ConnectionValue(syncConnection(f.connection)))
                add(subject to Value.Status(syncStatus(f.status)))
                if (f.typing) add(subject to Value.Typing(true))
            }
            // Send device connection status too. These devices are outside the friend list, but display online status
            // for other devices.
            for (d in state.devices) {
                val pk = d.key.pk
                if (d.home) continue
                if (d.online == true) {
                    add(Subject.Friend(pk) to Value.ConnectionValue(Connection.UDP))
                } else {
                    d.lastOnline?.let { add(Subject.Friend(pk) to Value.LastOnline(it.toULong())) }
                }
            }
            for ((chat, g) in chats) {
                // Only others are peers. Our own key is in the chat's `SelfKey` fact.
                for (peer in g.peers.filterNot { it.self }) {
                    val pk = peer.key.pk
                    val subject = Subject.Peer(chat, pk)
                    add(subject to Value.Present(true))
                    add(subject to Value.Name(peer.name))
                    add(subject to Value.RoleValue(syncRole(peer.role)))
                    if (peer.status != ToxUserStatus.NONE) add(subject to Value.Status(syncStatus(peer.status)))
                }
            }
        }

    // Messages.

    private fun kindOf(action: Boolean) = if (action) MessageKind.ACTION else MessageKind.NORMAL

    /** Record a message from a friend named [name]. */
    fun received(
        message: Message,
        name: String,
    ) {
        val graph = friendGraph(message.friend)
        val i = write(graph, Content.Received(null, name, Bytes.ofUtf8(message.text), kindOf(message.action)), message.time)
        store.setMessageEvent(message.id, i)
        theirs(graph, i)
    }

    private fun theirs(
        graph: GraphId,
        i: EventId,
    ) {
        latest[graph] = (home.index.rankOf(i) ?: return) to i
    }

    /** Record a message that the user wrote here. */
    fun wrote(
        message: Message,
        name: String,
    ) {
        val graph = friendGraph(message.friend)
        store.setMessageEvent(
            message.id,
            write(graph, Content.Send(name, Bytes.ofUtf8(message.text), kindOf(message.action)), message.time),
        )
    }

    /** Record that toxcore took our message. */
    fun accepted(message: Message) {
        val graph = friendGraph(message.friend)
        val i = store.messageEvent(message.id) ?: return
        if (!hasMark(i, Content.Sent::class.java)) write(graph, Content.Sent(i))
    }

    /** Record that the friend got our message. For a long message, we wait until all its parts have arrived. */
    fun delivered(message: Message) {
        val graph = friendGraph(message.friend)
        val i = store.messageEvent(message.id) ?: return
        if (store.messagesOf(i).all { it.delivered } && !hasMark(i, Content.Delivered::class.java)) write(graph, Content.Delivered(i))
    }

    /** Record an ended call and final outcome. */
    fun called(
        message: Message,
        name: String,
        started: Long,
    ) {
        val graph = friendGraph(message.friend)
        val call = message.call ?: return
        val i = write(graph, Content.CallStarted(name, !message.outgoing, call.video), started)
        store.setMessageEvent(message.id, i)
        val duration = if (call.outcome == CallOutcome.ANSWERED) (call.seconds * MILLIS).toULong() else null
        write(graph, Content.CallEnded(i, duration, call.outcome == CallOutcome.DECLINED && !message.outgoing), message.time)
        if (!message.outgoing && call.outcome == CallOutcome.MISSED) theirs(graph, i)
    }

    /** Record a new incoming or outgoing file transfer. [fileId] is the hex Tox file ID. */
    fun fileOffered(
        message: Message,
        name: String,
        fileId: String,
    ) {
        val graph = friendGraph(message.friend)
        val file = message.file ?: return
        val content = Content.File(name, fileId.unhexOrNull()?.let(Bytes::of), file.name, file.size.toULong(), !message.outgoing, null)
        val i = write(graph, content, message.time)
        store.setMessageEvent(message.id, i)
        if (!message.outgoing) theirs(graph, i)
    }

    /**
     * Return true if we should compute a completed file blob. We do this once for synced files.
     */
    fun holding(message: Message): Boolean {
        val i = store.messageEvent(message.id) ?: return false
        return !hasMark(i, Content.FileEnded::class.java) && holding.add(message.id)
    }

    /** Record how a file ended. [blob] is the completed file, or `null` if it failed. */
    fun fileEnded(
        message: Message,
        blob: BlobId?,
    ) {
        holding.remove(message.id)
        val graph = friendGraph(message.friend)
        val i = store.messageEvent(message.id) ?: return
        if (!hasMark(i, Content.FileEnded::class.java)) write(graph, Content.FileEnded(i, blob != null, blob))
    }

    /** Record that a file from a device can't go out, because no device had the blob. */
    fun fileFailed(
        event: EventId,
        friend: FriendKey,
    ) {
        val graph = friendGraph(friend)
        if (!hasMark(event, Content.FileEnded::class.java)) write(graph, Content.FileEnded(event, false, null))
    }

    fun groupMessage(
        message: GroupMessage,
        group: Group,
        selfName: String,
    ) {
        val chat = chatOf(group)
        val graph = GraphId.chat(chat)
        val bytes = Bytes.ofUtf8(message.text)
        val kind = kindOf(message.action)
        val to = message.to?.key?.pk
        val from = message.peerKey?.pk
        val content =
            when {
                message.outgoing && message.private && to != null -> Content.SendPrivately(to, selfName, bytes, kind)
                message.outgoing -> Content.Send(selfName, bytes, kind)
                message.private && from != null -> Content.ReceivedPrivately(from, message.peerName, bytes, kind)
                else -> Content.Received(from, message.peerName, bytes, kind)
            }
        val i = write(graph, content, message.time)
        store.setGroupMessageEvent(message.id, i)
        if (message.outgoing && message.sent) write(graph, Content.Sent(i))
        if (!message.outgoing) theirs(graph, i)
    }

    /** Record a group file once we know the filename. */
    fun groupFile(
        message: GroupMessage,
        group: Group,
    ) {
        val file = message.file ?: return
        if (file.name.isEmpty() || store.groupMessageEvent(message.id) != null) return
        val graph = graphOf(group)
        val content = Content.File(message.peerName, null, file.name, file.size.toULong(), !message.outgoing, null)
        val i = write(graph, content, message.time)
        store.setGroupMessageEvent(message.id, i)
        if (!message.outgoing) theirs(graph, i)
    }

    /**
     * Return true if we should compute a completed group file blob. We do this once for synced files.
     */
    fun holdingGroupFile(message: GroupMessage): Boolean {
        val i = store.groupMessageEvent(message.id) ?: return false
        return !hasMark(i, Content.FileEnded::class.java) && holdingGroup.add(message.id)
    }

    /** Record how a group file ended. [blob] is the completed file, or `null` if it failed. */
    fun groupFileEnded(
        message: GroupMessage,
        group: Group,
        blob: BlobId?,
    ) {
        holdingGroup.remove(message.id)
        val graph = graphOf(group)
        val i = store.groupMessageEvent(message.id) ?: return
        if (!hasMark(i, Content.FileEnded::class.java)) write(graph, Content.FileEnded(i, blob != null, blob))
    }

    /** Record that a group file from a device can't go out, because no device had the blob. */
    fun groupFileFailed(
        event: EventId,
        group: Group,
    ) {
        val graph = graphOf(group)
        if (!hasMark(event, Content.FileEnded::class.java)) write(graph, Content.FileEnded(event, false, null))
    }

    /** Record that a group message from a device went out as [message]. */
    fun groupSent(
        event: EventId,
        message: GroupMessage,
        graph: GraphId,
    ) {
        store.setGroupMessageEvent(message.id, event)
        if (message.sent) write(graph, Content.Sent(event))
    }

    /** Store a whole file as a blob for the devices. Return `null` if the file is gone. */
    private fun held(file: FileTransfer): BlobId? =
        if (file.file.exists()) BlobId(sha256(file.file)).also { store.addBlob(it, file.file) } else null

    /** Write old messages as events when a profile becomes a home. */
    fun backfill(state: ClientState) {
        val names = state.friends.associate { it.key to it.name }
        for (m in store.messagesWithoutEvent()) {
            val graph = friendGraph(m.friend)
            when {
                m.call != null -> {
                    called(m, if (m.outgoing) state.profile.name else names[m.friend].orEmpty(), m.time - m.call.seconds * MILLIS)
                }

                m.file != null -> {
                    fileOffered(m, if (m.outgoing) state.profile.name else names[m.friend].orEmpty(), store.fileId(m.id))
                    when (m.file.state) {
                        FileState.DONE -> {
                            held(m.file)?.let { fileEnded(m, it) }
                        }

                        FileState.CANCELLED -> {
                            fileEnded(m, null)
                        }

                        else -> {}
                    }
                }

                m.outgoing -> {
                    wrote(m, state.profile.name)
                    val i = store.messageEvent(m.id) ?: continue
                    write(graph, Content.Sent(i))
                    if (m.delivered) write(graph, Content.Delivered(i))
                }

                else -> {
                    received(m, names[m.friend].orEmpty())
                }
            }
        }
        val groups = state.groups.associateBy { it.id }
        for (m in store.groupMessagesWithoutEvent()) {
            val group = groups[m.group] ?: continue
            if (m.file == null) {
                groupMessage(m, group, state.profile.name)
                continue
            }
            groupFile(m, group)
            when (m.file.state) {
                FileState.DONE -> {
                    held(m.file)?.let { groupFileEnded(m, group, it) }
                }

                FileState.CANCELLED -> {
                    groupFileEnded(m, group, null)
                }

                else -> {}
            }
        }
        reconcile(state)
    }

    // Device events.

    /**
     * The groups we were connected to at the last reconcile. When we connect to another group, we send the messages and
     * files that wait for it.
     */
    private var inGroups = emptySet<GroupId>()

    /** Execute device events. */
    fun taken(
        events: List<Pair<EventId, Event>>,
        state: ClientState,
    ) {
        val friends = state.friends.associateBy { friendGraph(it.key) }
        val chats = state.groups.associateBy(::graphOf)
        for ((i, e) in events) {
            val friend = friends[e.graph]
            val group = chats[e.graph]
            val waits = e.content is Content.Send || e.content is Content.SendPrivately || e.content is Content.File
            if (group != null && !group.connected && waits) continue
            when (val c = e.content) {
                is Content.Send -> {
                    val text = c.message.toByteArray().decode()
                    if (friend != null) client.sendFor(i, friend.key, text, c.kind == MessageKind.ACTION)
                    if (group != null) client.sendGroupFor(i, group.id, text, c.kind == MessageKind.ACTION, null)
                }

                is Content.SendPrivately -> {
                    val to = group?.peers?.firstOrNull { it.key.pk == c.to } ?: continue
                    client.sendGroupFor(
                        i,
                        group.id,
                        c.message.toByteArray().decode(),
                        c.kind == MessageKind.ACTION,
                        Recipient(to.key, to.name),
                    )
                }

                is Content.File -> {
                    val blob = c.blob ?: continue
                    if (friend != null) client.sendFileFor(i, e.author, friend.key, c.name, blob)
                    if (group != null) {
                        if (group.kind == GroupKind.GROUP) {
                            client.shareFileFor(i, e.author, group.id, c.name, blob)
                        } else {
                            write(e.graph, Content.Refused(i, "Conferences don't take files."))
                        }
                    }
                }

                is Content.FileAnswered -> {
                    val message = store.messagesOf(c.file).firstOrNull() ?: continue
                    if (c.accepted) client.acceptFile(message) else client.cancelFile(message)
                }

                is Content.Wish -> {
                    if (c.subject == Subject.Account && c.value is Value.Avatar) {
                        client.setAvatarFor(e.author, (c.value as Value.Avatar).blob)
                    } else {
                        wish(c.subject, c.value, state)
                    }
                }

                is Content.WantFriend -> {
                    val key = FriendKey.of(c.pk)
                    val request = state.requests.firstOrNull { it.key == key }
                    when {
                        request != null -> {
                            client.accept(request)
                        }

                        state.friends.any { it.key == key } -> {}

                        else -> {
                            client.addFriendFor(c.pk, c.nospam, c.requestMessage.orEmpty())
                        }
                    }
                }

                is Content.UnwantFriend -> {
                    val key = FriendKey.of(c.pk)
                    state.requests.firstOrNull { it.key == key }?.let(client::decline)
                    if (state.friends.any { it.key == key }) client.delete(key)
                }

                is Content.NewChat -> {
                    val made =
                        if (c.kind == ChatKind.GROUP) {
                            client
                                .foundGroup(
                                    c.name,
                                    c.privacy == Privacy.PRIVATE,
                                ).getOrNull()
                                ?.let { ChatId.Group(it.bytes) }
                        } else {
                            client.foundConference(c.name).getOrNull()?.let { ChatId.Conference(it.bytes) }
                        }
                    write(home.graph, Content.ChatJoined(i, made))
                }

                is Content.JoinChat -> {
                    val joined =
                        client
                            .joinFor(
                                GroupId.of(c.chatId),
                                c.password.orEmpty(),
                            ).getOrNull()
                            ?.let { ChatId.Group(it.bytes) }
                    write(home.graph, Content.ChatJoined(i, joined))
                }

                is Content.InviteToChat -> {
                    chats.values.firstOrNull { chatOf(it) == c.chat }?.let { client.inviteFriend(it.id, FriendKey.of(c.friend)) }
                }

                is Content.AnswerInvite -> {
                    val v = home.state.invites[c.invite] ?: continue
                    val invite =
                        state.invites.firstOrNull { it.friend.pk == v.from && it.data.unhexOrNull()?.let(Bytes::of) == v.data }
                    if (invite == null) {
                        // Another device answered the invite first.
                        val chat = v.chat?.takeIf { it in home.state.joinedChats }
                        if (c.join) write(home.graph, Content.InviteJoined(c.invite, chat, false))
                    } else if (c.join) {
                        val joined = client.joinInvite(invite, c.password.orEmpty())
                        val chat = joined?.let { chatOf(it, invite.kind) }
                        write(home.graph, Content.InviteJoined(c.invite, chat, false))
                    } else {
                        client.dropInvite(invite)
                    }
                }

                is Content.SettingContent, is Content.ClearSetting -> {
                    applySettings(state)
                }

                is Content.RelayBot -> {
                    chats.values
                        .firstOrNull {
                            chatOf(
                                it,
                            ) == c.chat
                        }?.let { client.setRelayBot(it.id, if (c.relays) PeerKey.of(c.bot) else null) }
                }

                is Content.ReadUpTo -> {
                    readUpTo(c.graph, c.rank, friends[c.graph], chats[c.graph])
                }

                is Content.DeviceGone -> {
                    client.delete(FriendKey.of(c.pk))
                }

                is Content.DeviceInfo -> {
                    client.devicesChanged()
                }

                else -> {}
            }
        }
    }

    /** Mark local chats read when a linked device sends `SessionMessage.Read`. */
    fun readMarks(
        marks: List<ReadMark>,
        state: ClientState,
    ) {
        val friends = state.friends.associateBy { friendGraph(it.key) }
        val chats = state.groups.associateBy { graphOf(it) }
        for (mark in marks) readUpTo(mark.graph, mark.rank, friends[mark.graph], chats[mark.graph])
    }

    /** Mark a chat read here that a device read up to [rank]. We may have a newer message that the device doesn't know. */
    private fun readUpTo(
        graph: GraphId,
        rank: ULong,
        friend: Friend?,
        group: Group?,
    ) {
        if ((latest[graph]?.first ?: 0u) > rank) return
        friend?.let { client.readHere(it.key) }
        group?.let { client.readGroupHere(it.id) }
    }

    /** Apply the account's chat settings to the client: mutes and the picture format. */
    private fun applySettings(state: ClientState) {
        for (f in state.friends) {
            val graph = friendGraph(f.key)
            val settings = home.state.settings[Scope.Conversation(graph)]
            val mute = (settings?.get(MUTE_KIND)?.value as? Setting.Mute)?.let { Mute(it.until?.toLong(), false) }
            if (mute?.until != f.mute?.until || (mute == null) != (f.mute == null)) client.mute(f.key, mute)
            val qoi = (settings?.get(PICTURES_KIND)?.value as? Setting.PictureFormat)?.format == PictureEncoding.QOI
            if (qoi != f.picturesAsQoi) client.setPicturesAsQoi(f.key, qoi)
        }
        for (g in state.groups) {
            val chat = chatOf(g)
            val mute =
                (
                    home.state.settings[Scope.Conversation(GraphId.chat(chat))]
                        ?.get(MUTE_KIND)
                        ?.value as? Setting.Mute
                )?.let {
                    Mute(it.until?.toLong(), it.mentions)
                }
            if (mute != g.mute) client.muteGroup(g.id, mute)
        }
    }

    /** Carry out a wish from a device through Tox. The facts come later, from the next client state. */
    private fun wish(
        subject: Subject,
        value: Value,
        state: ClientState,
    ) {
        when (subject) {
            Subject.Account -> {
                when (value) {
                    is Value.Name -> {
                        client.setName(value.name)
                    }

                    is Value.StatusMessage -> {
                        client.setStatusMessage(value.message)
                    }

                    is Value.Status -> {
                        client.setStatus(toxStatus(value.status))
                    }

                    else -> {}
                }
            }

            is Subject.Chat -> {
                val group = state.groups.firstOrNull { chatOf(it) == subject.chat } ?: return
                when (value) {
                    is Value.Topic -> {
                        client.setTopic(group.id, value.topic)
                    }

                    is Value.PrivacyValue -> {
                        client.setGroupPrivacy(group.id, value.privacy == Privacy.PRIVATE)
                    }

                    is Value.Password -> {
                        client.setGroupPassword(group.id, value.password)
                    }

                    is Value.PeerLimit -> {
                        client.setPeerLimit(group.id, value.limit.toInt())
                    }

                    is Value.TopicLock -> {
                        client.setTopicLock(group.id, value.locked)
                    }

                    Value.Joined(false) -> {
                        client.leaveGroup(group.id)
                    }

                    else -> {}
                }
            }

            is Subject.Peer -> {
                val group = state.groups.firstOrNull { chatOf(it) == subject.chat } ?: return
                val peer = PeerKey.of(subject.pk)
                when (value) {
                    is Value.RoleValue -> {
                        client.setRole(group.id, peer, toxRole(value.role))
                    }

                    Value.Present(false) -> {
                        client.kick(group.id, peer)
                    }

                    else -> {}
                }
            }

            is Subject.Friend -> {}
        }
    }

    private companion object {
        const val MILLIS = 1000L
        val MUTE_KIND = Setting.Mute(null, false).kind
        val PICTURES_KIND = Setting.PictureFormat(PictureEncoding.ORIGINAL).kind
    }
}

internal fun syncConnection(connection: ToxConnection) =
    when (connection) {
        ToxConnection.NONE -> chat.tox.sync.Connection.NONE
        ToxConnection.TCP -> chat.tox.sync.Connection.TCP
        ToxConnection.UDP -> chat.tox.sync.Connection.UDP
    }
