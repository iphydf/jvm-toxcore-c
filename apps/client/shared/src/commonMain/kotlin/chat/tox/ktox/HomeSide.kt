package chat.tox.ktox

import chat.tox.sync.BlobId
import chat.tox.sync.Bytes
import chat.tox.sync.CallState
import chat.tox.sync.ChatId
import chat.tox.sync.ChatKind
import chat.tox.sync.Connection
import chat.tox.sync.Content
import chat.tox.sync.Event
import chat.tox.sync.EventId
import chat.tox.sync.GraphId
import chat.tox.sync.Kept
import chat.tox.sync.MessageKind
import chat.tox.sync.PictureEncoding
import chat.tox.sync.Privacy
import chat.tox.sync.PublicKey
import chat.tox.sync.Scope
import chat.tox.sync.Setting
import chat.tox.sync.Subject
import chat.tox.sync.Value
import im.tox.tox4j.core.enums.ToxConnection
import im.tox.tox4j.core.enums.ToxGroupPrivacyState
import im.tox.tox4j.core.enums.ToxUserStatus

/** The calls that [HomeSide] makes to the client running the Tox of the account: a [ToxClient], or a stand-in in tests. */
internal interface HomeClient : Client {
    fun addFriendFor(
        pk: PublicKey,
        nospam: UInt?,
        message: String,
    )

    fun dropInvite(invite: GroupInvite)

    fun foundConference(name: String): Result<GroupId>

    fun foundGroup(
        name: String,
        private: Boolean,
    ): Result<GroupId>

    fun joinFor(
        chatId: ByteArray,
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
 * The home part of a [ToxClient]. It writes Tox activity here as events and carries out device events. Facts come from
 * the published state of the client, and messages come as the client stores them. It runs on the Tox thread.
 */
internal class HomeSide(
    private val client: HomeClient,
    private val store: Store,
    val home: Home,
) {
    private val account = home.account

    /** The rank and ID of the newest message to us in each chat, for the read marks. */
    private val latest = HashMap<GraphId, Pair<ULong, EventId>>()

    /** Files that ended well, while we work out their blobs. */
    private val holding = HashSet<MessageId>()
    private val holdingGroup = HashSet<MessageId>()

    fun graphOf(group: Group) = chatOf(group)?.let(GraphId::chat)

    fun friendGraph(key: FriendKey) = keyOf(key.hex)?.let { GraphId.friend(account, it) }

    private fun chatOf(group: Group): ChatId? =
        group.id.hex.unhexOrNull()?.let {
            if (group.kind ==
                GroupKind.GROUP
            ) {
                ChatId.Group(Bytes.of(it))
            } else {
                ChatId.Conference(Bytes.of(it))
            }
        }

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

    /** Writes facts that the client shows and the account events lack. */
    fun reconcile(state: ClientState) {
        val connected = state.groups.filter { it.connected }
        for (group in connected.filter { it.id !in inGroups }) {
            val graph = graphOf(group) ?: continue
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

        val friends = state.friends.mapNotNull { f -> keyOf(f.key.hex)?.let { it to f } }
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
        val requests = state.requests.mapNotNull { r -> keyOf(r.key.hex)?.let { it to r } }
        for ((pk, r) in requests) {
            val f = home.state.friends[pk]
            if (f == null || (!f.wanted && f.request != r.message)) write(home.graph, Content.FriendRequest(pk, r.message))
        }
        // Gone here: deleted, or a request declined.
        val here = (friends.map { it.first } + requests.map { it.first }).toSet()
        for ((pk, f) in home.state.friends.toList()) {
            if ((f.wanted || f.request != null) && pk !in here && !home.isDevice(pk) && pk != account) {
                write(home.graph, Content.UnwantFriend(pk))
            }
        }

        val chats = state.groups.mapNotNull { g -> chatOf(g)?.let { it to g } }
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
                    g.peers.firstOrNull { it.self }?.let { self -> keyOf(self.key)?.let { fact(subject, Value.SelfKey(it)) } }
                }
            }
            val graph = GraphId.chat(chat)
            setting(graph, MUTE_KIND, g.mute?.let { Setting.Mute(it.until?.toULong(), it.mentions) })
            val bot = home.state.relayBots[chat]
            val wanted = g.relayBot?.let(::keyOf)
            if (wanted != null && wanted != bot) write(home.graph, Content.RelayBot(chat, wanted, true))
            if (wanted == null && bot != null) write(home.graph, Content.RelayBot(chat, bot, false))
        }
        for (chat in home.state.joinedChats) if (chat !in chats.map { it.first }) fact(Subject.Chat(chat), Value.Joined(false))

        for (invite in state.invites) {
            val pk = keyOf(invite.friend.hex) ?: continue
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

        // Read marks for chats read here.
        val unread =
            friends.associate { (pk, f) -> GraphId.friend(account, pk) to f.unread } +
                chats.associate { (c, g) -> GraphId.chat(c) to g.unread }
        for ((graph, n) in unread) {
            if (n != 0) continue
            val (rank, i) = latest[graph] ?: continue
            val read = home.state.read[graph]
            if (read == null || read.first < rank) write(home.graph, Content.ReadUpTo(graph, i, rank))
        }

        home.setLive(liveOf(state, friends, chats))
    }

    /** The avatar of the account or a friend: its blob, or none where there was one. */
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

    /** Write or clear (null) a conversation setting unless the account has it already. */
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

    /** Live facts for the devices in session. */
    private fun liveOf(
        state: ClientState,
        friends: List<Pair<PublicKey, Friend>>,
        chats: List<Pair<ChatId, Group>>,
    ): List<Pair<Subject, Value>> =
        buildList {
            add(Subject.Account to Value.ConnectionValue(syncConnection(state.profile.connection)))
            // Devices take calls through us.
            add(Subject.Account to Value.CallRelay(true))
            // Ringing until it's answered here or on a device.
            state.call?.let { call ->
                val pk = keyOf(call.friend.hex) ?: return@let
                val ringing = !call.outgoing && call.ringing
                add(Subject.Friend(pk) to Value.Call(if (ringing) CallState.Ringing(call.friendVideo) else CallState.Answered))
            }
            for ((pk, f) in friends) {
                if (!f.online) continue
                val subject = Subject.Friend(pk)
                add(subject to Value.ConnectionValue(syncConnection(f.connection)))
                add(subject to Value.Status(syncStatus(f.status)))
                if (f.typing) add(subject to Value.Typing(true))
            }
            // Send the connection of the devices as well. Devices aren't friends here, but the other devices show this connection.
            for (d in state.devices) {
                val pk = keyOf(d.key) ?: continue
                if (!d.home && d.online == true) add(Subject.Friend(pk) to Value.ConnectionValue(Connection.UDP))
            }
            for ((chat, g) in chats) {
                for (peer in g.peers) {
                    val pk = keyOf(peer.key) ?: continue
                    val subject = Subject.Peer(chat, pk)
                    add(subject to Value.Present(true))
                    add(subject to Value.Name(peer.name))
                    add(subject to Value.RoleValue(syncRole(peer.role)))
                    if (peer.status != ToxUserStatus.NONE) add(subject to Value.Status(syncStatus(peer.status)))
                }
            }
        }

    // Messages, as the client stores them.

    private fun kindOf(action: Boolean) = if (action) MessageKind.ACTION else MessageKind.NORMAL

    /** A message from a friend, named [name]. */
    fun received(
        message: Message,
        name: String,
    ) {
        val graph = friendGraph(message.friend) ?: return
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

    /** A message the user wrote here. */
    fun wrote(
        message: Message,
        name: String,
    ) {
        val graph = friendGraph(message.friend) ?: return
        store.setMessageEvent(
            message.id,
            write(graph, Content.Send(name, Bytes.ofUtf8(message.text), kindOf(message.action)), message.time),
        )
    }

    /** toxcore took our message. */
    fun accepted(message: Message) {
        val graph = friendGraph(message.friend) ?: return
        val i = store.messageEvent(message.id) ?: return
        if (!hasMark(i, Content.Sent::class.java)) write(graph, Content.Sent(i))
    }

    /** The friend got our message: for a long one, all its parts. */
    fun delivered(message: Message) {
        val graph = friendGraph(message.friend) ?: return
        val i = store.messageEvent(message.id) ?: return
        if (store.messagesOf(i).all { it.delivered } && !hasMark(i, Content.Delivered::class.java)) write(graph, Content.Delivered(i))
    }

    /** A call that ended, with its outcome. */
    fun called(
        message: Message,
        name: String,
        started: Long,
    ) {
        val graph = friendGraph(message.friend) ?: return
        val call = message.call ?: return
        val i = write(graph, Content.CallStarted(name, !message.outgoing, call.video), started)
        store.setMessageEvent(message.id, i)
        val duration = if (call.outcome == CallOutcome.ANSWERED) (call.seconds * MILLIS).toULong() else null
        write(graph, Content.CallEnded(i, duration, call.outcome == CallOutcome.DECLINED && !message.outgoing), message.time)
        if (!message.outgoing && call.outcome == CallOutcome.MISSED) theirs(graph, i)
    }

    /** A file starts: from a friend, or from the user here. [fileId] is the Tox file ID in hex. */
    fun fileOffered(
        message: Message,
        name: String,
        fileId: String,
    ) {
        val graph = friendGraph(message.friend) ?: return
        val file = message.file ?: return
        val content = Content.File(name, fileId.unhexOrNull()?.let(Bytes::of), file.name, file.size.toULong(), !message.outgoing, null)
        val i = write(graph, content, message.time)
        store.setMessageEvent(message.id, i)
        if (!message.outgoing) theirs(graph, i)
    }

    /** Whether to work out the blob of a file that ended well: once, and only for a file the devices know. */
    fun holding(message: Message): Boolean {
        val i = store.messageEvent(message.id) ?: return false
        return !hasMark(i, Content.FileEnded::class.java) && holding.add(message.id)
    }

    /** A file ended: well, as [blob], or not at all (null). */
    fun fileEnded(
        message: Message,
        blob: BlobId?,
    ) {
        holding.remove(message.id)
        val graph = friendGraph(message.friend) ?: return
        val i = store.messageEvent(message.id) ?: return
        if (!hasMark(i, Content.FileEnded::class.java)) write(graph, Content.FileEnded(i, blob != null, blob))
    }

    /** A device's file that can't go: it didn't have the blob. */
    fun fileFailed(
        event: EventId,
        friend: FriendKey,
    ) {
        val graph = friendGraph(friend) ?: return
        if (!hasMark(event, Content.FileEnded::class.java)) write(graph, Content.FileEnded(event, false, null))
    }

    fun groupMessage(
        message: GroupMessage,
        group: Group,
        selfName: String,
    ) {
        val chat = chatOf(group) ?: return
        val graph = GraphId.chat(chat)
        val bytes = Bytes.ofUtf8(message.text)
        val kind = kindOf(message.action)
        val to = message.to?.let { keyOf(it.key) }
        val from = keyOf(message.peerKey)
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

    /** A file in a group: written once we know its name. */
    fun groupFile(
        message: GroupMessage,
        group: Group,
    ) {
        val file = message.file ?: return
        if (file.name.isEmpty() || store.groupMessageEvent(message.id) != null) return
        val graph = graphOf(group) ?: return
        val content = Content.File(message.peerName, null, file.name, file.size.toULong(), !message.outgoing, null)
        val i = write(graph, content, message.time)
        store.setGroupMessageEvent(message.id, i)
        if (!message.outgoing) theirs(graph, i)
    }

    /** Whether to work out the blob of a group file that came whole: once, for a file the devices know. */
    fun holdingGroupFile(message: GroupMessage): Boolean {
        val i = store.groupMessageEvent(message.id) ?: return false
        return !hasMark(i, Content.FileEnded::class.java) && holdingGroup.add(message.id)
    }

    /** A group file ended: whole, as [blob], or not at all (null). */
    fun groupFileEnded(
        message: GroupMessage,
        group: Group,
        blob: BlobId?,
    ) {
        holdingGroup.remove(message.id)
        val graph = graphOf(group) ?: return
        val i = store.groupMessageEvent(message.id) ?: return
        if (!hasMark(i, Content.FileEnded::class.java)) write(graph, Content.FileEnded(i, blob != null, blob))
    }

    /** A device's group file that can't go: it didn't have the blob. */
    fun groupFileFailed(
        event: EventId,
        group: Group,
    ) {
        val graph = graphOf(group) ?: return
        if (!hasMark(event, Content.FileEnded::class.java)) write(graph, Content.FileEnded(event, false, null))
    }

    /** A group message a device wrote, which went out as [message]. */
    fun groupSent(
        event: EventId,
        message: GroupMessage,
        graph: GraphId,
    ) {
        store.setGroupMessageEvent(message.id, event)
        if (message.sent) write(graph, Content.Sent(event))
    }

    /** Writes old messages as events when a profile becomes a home. */
    fun backfill(state: ClientState) {
        val names = state.friends.associate { it.key to it.name }
        for (m in store.messagesWithoutEvent()) {
            val graph = friendGraph(m.friend) ?: continue
            when {
                m.call != null -> {
                    called(m, if (m.outgoing) state.profile.name else names[m.friend].orEmpty(), m.time - m.call.seconds * MILLIS)
                }

                m.file != null -> {
                    fileOffered(m, if (m.outgoing) state.profile.name else names[m.friend].orEmpty(), store.fileId(m.id))
                    when (m.file.state) {
                        FileState.DONE -> {
                            if (m.file.file.exists()) {
                                val blob = BlobId(sha256(m.file.file))
                                store.addBlob(blob, m.file.file)
                                fileEnded(m, blob)
                            }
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
        for (m in store.groupMessagesWithoutEvent()) groups[m.group]?.let { groupMessage(m, it, state.profile.name) }
        reconcile(state)
    }

    // Device events.

    /** The groups we were connected to at the last reconcile. When we connect to another group, we send the messages and files that wait for it. */
    private var inGroups = emptySet<GroupId>()

    /** Carries out a device's events. */
    fun taken(
        events: List<Pair<EventId, Event>>,
        state: ClientState,
    ) {
        val friends = state.friends.mapNotNull { f -> friendGraph(f.key)?.let { it to f } }.toMap()
        val chats = state.groups.mapNotNull { g -> chatOf(g)?.let { GraphId.chat(it) to g } }.toMap()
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
                    val to = group?.peers?.firstOrNull { keyOf(it.key) == c.to } ?: continue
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
                    val key = FriendKey(hexOf(c.pk))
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
                    val key = FriendKey(hexOf(c.pk))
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
                                ?.let { ChatId.Group(Bytes.of(it.hex.unhex())) }
                        } else {
                            client.foundConference(c.name).getOrNull()?.let { ChatId.Conference(Bytes.of(it.hex.unhex())) }
                        }
                    write(home.graph, Content.ChatJoined(i, made))
                }

                is Content.JoinChat -> {
                    val joined =
                        client
                            .joinFor(
                                c.chatId.toByteArray(),
                                c.password.orEmpty(),
                            ).getOrNull()
                            ?.let { ChatId.Group(Bytes.of(it.hex.unhex())) }
                    write(home.graph, Content.ChatJoined(i, joined))
                }

                is Content.InviteToChat -> {
                    chats.values.firstOrNull { chatOf(it) == c.chat }?.let { client.inviteFriend(it.id, FriendKey(hexOf(c.friend))) }
                }

                is Content.AnswerInvite -> {
                    val v = home.state.invites[c.invite] ?: continue
                    val invite =
                        state.invites.firstOrNull { keyOf(it.friend.hex) == v.from && it.data.unhexOrNull()?.let(Bytes::of) == v.data }
                            ?: continue
                    if (c.join) {
                        val joined = client.joinInvite(invite, c.password.orEmpty())
                        val chat =
                            joined?.let {
                                if (invite.kind ==
                                    GroupKind.GROUP
                                ) {
                                    ChatId.Group(Bytes.of(it.hex.unhex()))
                                } else {
                                    ChatId.Conference(Bytes.of(it.hex.unhex()))
                                }
                            }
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
                        }?.let { client.setRelayBot(it.id, if (c.relays) hexOf(c.bot) else null) }
                }

                is Content.ReadUpTo -> {
                    friends[c.graph]?.let { client.readHere(it.key) }
                    chats[c.graph]?.let { client.readGroupHere(it.id) }
                }

                is Content.DeviceGone -> {
                    client.delete(FriendKey(hexOf(c.pk)))
                }

                else -> {}
            }
        }
    }

    /** Applies the chat settings of the account to the client: mutes and the picture format. */
    private fun applySettings(state: ClientState) {
        for (f in state.friends) {
            val graph = friendGraph(f.key) ?: continue
            val settings = home.state.settings[Scope.Conversation(graph)]
            val mute = (settings?.get(MUTE_KIND)?.value as? Setting.Mute)?.let { Mute(it.until?.toLong(), false) }
            if (mute?.until != f.mute?.until || (mute == null) != (f.mute == null)) client.mute(f.key, mute)
            val qoi = (settings?.get(PICTURES_KIND)?.value as? Setting.PictureFormat)?.format == PictureEncoding.QOI
            if (qoi != f.picturesAsQoi) client.setPicturesAsQoi(f.key, qoi)
        }
        for (g in state.groups) {
            val chat = chatOf(g) ?: continue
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

    /** Carries out a wish of a device through Tox. The facts follow from the next state of the client. */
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
                val peer = hexOf(subject.pk)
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
