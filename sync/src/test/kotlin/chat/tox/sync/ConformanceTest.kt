package chat.tox.sync

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.fail

/**
 * Runs the shared conformance cases in `src/testFixtures/resources/conformance`.
 * `tools/update-sync-conformance` copies them in. Passing them means that we
 * encode, decode and sync the same way as other implementations.
 */
class ConformanceTest {
    @Test
    fun codec() = cases("codec", ::codec)

    @Test
    fun state() = cases("state", ::state)

    @Test
    fun store() = cases("store", ::store)

    @Test
    fun session() = cases("session", ::session)
}

/** Collect test case failures. */
private class Check {
    val failures = mutableListOf<String>()

    fun check(
        what: String,
        expected: Any?,
        actual: Any?,
    ) {
        if (expected != actual) failures.add("$what\n  expected ${Json.encode(expected)}\n  actual   ${Json.encode(actual)}")
    }
}

private typealias Case = Pair<String, (Check) -> Unit>

private fun cases(
    file: String,
    run: (Any?) -> List<Case>,
) {
    val text =
        ConformanceTest::class.java.getResourceAsStream("/conformance/$file.json")?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: fail("No $file.json in the resources")
    val failed =
        run(Json.parse(text)).mapNotNull { (name, test) ->
            val c = Check()
            try {
                test(c)
            } catch (e: Exception) {
                c.failures.add("threw $e")
            }
            if (c.failures.isEmpty()) null else "$file: $name\n" + c.failures.joinToString("\n")
        }
    if (failed.isNotEmpty()) fail(failed.joinToString("\n\n"))
}

/** Upper bound on session rounds. */
private const val MAX_ROUNDS = 1000

// JSON access

@Suppress("UNCHECKED_CAST")
private operator fun Any?.get(k: String): Any? = (this as? Map<String, Any?>)?.get(k)

private fun items(v: Any?): List<Any?> = v as? List<*> ?: emptyList()

private fun text(v: Any?): String = v as? String ?: error("Not text: $v")

private fun num(v: Any?): BigInteger = v as? BigInteger ?: error("Not an integer: $v")

private fun ulong(v: Any?): ULong = num(v).toLong().toULong()

private fun long(v: Any?): Long = num(v).toLong()

private fun flag(v: Any?): Boolean = v as? Boolean ?: error("Not a flag: $v")

private fun bytes(v: Any?): Bytes = Bytes.fromHex(text(v)) ?: error("Not hex: $v")

private fun hex(b: Bytes): String = b.hex()

private fun json(n: ULong): BigInteger = BigInteger(n.toString())

private fun json(n: Long): BigInteger = BigInteger.valueOf(n)

private fun <T> optional(
    v: Any?,
    f: (Any?) -> T,
): T? = if (v == null) null else f(v)

/** Parse a fieldless tag or a one-key object. */
private fun variant(v: Any?): Pair<String, Any?> =
    when {
        v is String -> v to null
        v is Map<*, *> && v.size == 1 -> v.entries.first().let { (k, x) -> k as String to x }
        else -> error("Not a variant: $v")
    }

private fun tagged(
    k: String,
    v: Any?,
): Map<String, Any?> = mapOf(k to v)

private fun obj(vararg entries: Pair<String, Any?>): Map<String, Any?> = mapOf(*entries)

private fun sorted(values: List<Any?>): List<Any?> = Json.sorted(values)

// JSON value conversion

private fun pk(v: Any?): PublicKey = PublicKey(bytes(v))

private fun pkJson(k: PublicKey): String = hex(k.bytes)

private fun held(v: Any?): HeldAccount {
    val a = v as Map<*, *>
    return HeldAccount(pk(a["account"]), text(a["name"]), flag(a["home"]))
}

private fun heldJson(a: HeldAccount): Map<String, Any?> = obj("account" to pkJson(a.account), "name" to a.name, "home" to a.home)

private fun eventId(v: Any?): EventId = EventId(bytes(v))

private fun idJson(i: EventId): String = hex(i.bytes)

private fun ids(v: Any?): List<EventId> = items(v).map(::eventId)

private fun idsJson(ids: List<EventId>): List<Any?> = ids.map(::idJson)

private fun graph(v: Any?): GraphId = GraphId(bytes(v))

private fun graphJson(g: GraphId): String = hex(g.bytes)

private fun blobJson(b: BlobId?): String? = b?.let { hex(it.bytes) }

private fun blob(v: Any?): BlobId? = optional(v) { BlobId(bytes(it)) }

private fun chatOf(v: Any?): ChatId {
    val (k, i) = variant(v)
    return when (k) {
        "group" -> ChatId.Group(bytes(i))
        "conference" -> ChatId.Conference(bytes(i))
        else -> error("Not a chat: $v")
    }
}

private fun chatJson(c: ChatId): Map<String, Any?> =
    when (c) {
        is ChatId.Group -> tagged("group", hex(c.id))
        is ChatId.Conference -> tagged("conference", hex(c.id))
    }

private fun subjectOf(v: Any?): Subject {
    val (k, x) = variant(v)
    return when (k) {
        "account" -> Subject.Account
        "friend" -> Subject.Friend(pk(x))
        "chat" -> Subject.Chat(chatOf(x))
        "peer" -> Subject.Peer(chatOf(x["chat"]), pk(x["pk"]))
        else -> error("Not a subject: $v")
    }
}

private fun subjectJson(s: Subject): Any =
    when (s) {
        Subject.Account -> "account"
        is Subject.Friend -> tagged("friend", pkJson(s.pk))
        is Subject.Chat -> tagged("chat", chatJson(s.chat))
        is Subject.Peer -> tagged("peer", obj("chat" to chatJson(s.chat), "pk" to pkJson(s.pk)))
    }

private val statuses = listOf("online", "away", "busy")
private val connections = listOf("none", "tcp", "udp")
private val roles = listOf("founder", "moderator", "user", "observer")
private val privacies = listOf("public", "private")
private val voiceStates = listOf("everyone", "moderators", "founder")
private val encodings = listOf("original", "qoi")

/** Look up an enum value using ordered [names]. */
private fun <E : Enum<E>> named(
    names: List<String>,
    values: List<E>,
    v: Any?,
): E = values[names.indexOf(text(v)).also { require(it >= 0) { "Not a name: $v" } }]

private fun nameOf(
    names: List<String>,
    e: Enum<*>,
): String = names[e.ordinal]

private fun valueOf(j: Any?): Value {
    val (k, v) = variant(j)
    return when (k) {
        "name" -> {
            Value.Name(text(v))
        }

        "status_message" -> {
            Value.StatusMessage(text(v))
        }

        "status" -> {
            Value.Status(named(statuses, UserStatus.entries, v))
        }

        "connection" -> {
            Value.ConnectionValue(named(connections, Connection.entries, v))
        }

        "typing" -> {
            Value.Typing(flag(v))
        }

        "topic" -> {
            Value.Topic(text(v))
        }

        "role" -> {
            Value.RoleValue(named(roles, Role.entries, v))
        }

        "privacy" -> {
            Value.PrivacyValue(named(privacies, Privacy.entries, v))
        }

        "peer_limit" -> {
            Value.PeerLimit(ulong(v).toUInt())
        }

        "password" -> {
            Value.Password(text(v))
        }

        "topic_lock" -> {
            Value.TopicLock(flag(v))
        }

        "voice_state" -> {
            Value.VoiceStateValue(named(voiceStates, VoiceState.entries, v))
        }

        "joined" -> {
            Value.Joined(flag(v))
        }

        "self_name" -> {
            Value.SelfName(text(v))
        }

        "present" -> {
            Value.Present(flag(v))
        }

        "address" -> {
            Value.Address(bytes(v))
        }

        "call" -> {
            val (c, r) = variant(v)
            Value.Call(
                when (c) {
                    "none" -> CallState.None
                    "ringing" -> CallState.Ringing(flag(r["video"]))
                    "answered" -> CallState.Answered
                    else -> error("Not a call: $v")
                },
            )
        }

        "call_relay" -> {
            Value.CallRelay(flag(v))
        }

        "self_key" -> {
            Value.SelfKey(pk(v))
        }

        "avatar" -> {
            Value.Avatar(blob(v))
        }

        "last_online" -> {
            Value.LastOnline(ulong(v))
        }

        else -> {
            error("Not a value: $j")
        }
    }
}

private fun valueJson(v: Value): Map<String, Any?> =
    when (v) {
        is Value.Name -> {
            tagged("name", v.name)
        }

        is Value.StatusMessage -> {
            tagged("status_message", v.message)
        }

        is Value.Status -> {
            tagged("status", nameOf(statuses, v.status))
        }

        is Value.ConnectionValue -> {
            tagged("connection", nameOf(connections, v.connection))
        }

        is Value.Typing -> {
            tagged("typing", v.typing)
        }

        is Value.Topic -> {
            tagged("topic", v.topic)
        }

        is Value.RoleValue -> {
            tagged("role", nameOf(roles, v.role))
        }

        is Value.PrivacyValue -> {
            tagged("privacy", nameOf(privacies, v.privacy))
        }

        is Value.PeerLimit -> {
            tagged("peer_limit", json(v.limit.toULong()))
        }

        is Value.Password -> {
            tagged("password", v.password)
        }

        is Value.TopicLock -> {
            tagged("topic_lock", v.locked)
        }

        is Value.VoiceStateValue -> {
            tagged("voice_state", nameOf(voiceStates, v.state))
        }

        is Value.Joined -> {
            tagged("joined", v.joined)
        }

        is Value.SelfName -> {
            tagged("self_name", v.name)
        }

        is Value.Present -> {
            tagged("present", v.present)
        }

        is Value.Address -> {
            tagged("address", hex(v.address))
        }

        is Value.Call -> {
            tagged(
                "call",
                when (val c = v.state) {
                    CallState.None -> "none"
                    is CallState.Ringing -> tagged("ringing", obj("video" to c.video))
                    CallState.Answered -> "answered"
                },
            )
        }

        is Value.CallRelay -> {
            tagged("call_relay", v.relays)
        }

        is Value.SelfKey -> {
            tagged("self_key", pkJson(v.pk))
        }

        is Value.LastOnline -> {
            tagged("last_online", json(v.time))
        }

        is Value.Avatar -> {
            tagged("avatar", blobJson(v.blob))
        }

        is Value.Unknown -> {
            tagged("unknown", json(v.unknownKind))
        }
    }

private fun factJson(f: Pair<Subject, Value>): List<Any?> = listOf(subjectJson(f.first), valueJson(f.second))

private fun factOf(v: Any?): Pair<Subject, Value> =
    items(v).let { if (it.size == 2) subjectOf(it[0]) to valueOf(it[1]) else error("Not a fact: $v") }

private fun scopeOf(v: Any?): Scope {
    val (k, g) = variant(v)
    return when (k) {
        "account" -> Scope.Account
        "conversation" -> Scope.Conversation(graph(g))
        else -> error("Not a scope: $v")
    }
}

private fun scopeJson(s: Scope): Any =
    when (s) {
        Scope.Account -> "account"
        is Scope.Conversation -> tagged("conversation", graphJson(s.graph))
        is Scope.Unknown -> tagged("unknown", json(s.tag))
    }

private fun settingOf(v: Any?): Setting {
    val (k, x) = variant(v)
    return when (k) {
        "mute" -> Setting.Mute(optional(x["until"], ::ulong), flag(x["mentions"]))
        "picture_format" -> Setting.PictureFormat(named(encodings, PictureEncoding.entries, x))
        else -> error("Not a setting: $v")
    }
}

private fun settingJson(s: Setting): Map<String, Any?> =
    when (s) {
        is Setting.Mute -> tagged("mute", obj("until" to s.until?.let(::json), "mentions" to s.mentions))
        is Setting.PictureFormat -> tagged("picture_format", nameOf(encodings, s.format))
        is Setting.Unknown -> tagged("unknown", json(s.unknownKind))
    }

private fun kindOf(v: Any?): MessageKind =
    when (v) {
        "action" -> MessageKind.ACTION
        "normal" -> MessageKind.NORMAL
        else -> error("Not a message kind: $v")
    }

private fun kindJson(k: MessageKind): String = if (k == MessageKind.ACTION) "action" else "normal"

private fun chatKindOf(v: Any?): ChatKind =
    when (v) {
        "group" -> ChatKind.GROUP
        "conference" -> ChatKind.CONFERENCE
        else -> error("Not a chat kind: $v")
    }

private fun chatKindJson(k: ChatKind): String = if (k == ChatKind.GROUP) "group" else "conference"

private fun contentOf(j: Any?): Content {
    val (k, c) = variant(j)
    return when (k) {
        "received" -> {
            Content.Received(optional(c["from"], ::pk), text(c["sender"]), bytes(c["message"]), kindOf(c["kind"]))
        }

        "send" -> {
            Content.Send(text(c["sender"]), bytes(c["message"]), kindOf(c["kind"]))
        }

        "sent" -> {
            Content.Sent(eventId(c["intent"]))
        }

        "delivered" -> {
            Content.Delivered(eventId(c["intent"]))
        }

        "notice" -> {
            Content.Notice(text(c["text"]))
        }

        "file" -> {
            Content.File(
                text(c["sender"]),
                optional(c["file_id"], ::bytes),
                text(c["name"]),
                ulong(c["size"]),
                flag(c["incoming"]),
                blob(c["blob"]),
            )
        }

        "file_ended" -> {
            Content.FileEnded(eventId(c["file"]), flag(c["ok"]), blob(c["blob"]))
        }

        "file_answered" -> {
            Content.FileAnswered(eventId(c["file"]), flag(c["accepted"]))
        }

        "call" -> {
            Content.CallStarted(text(c["sender"]), flag(c["incoming"]), flag(c["video"]))
        }

        "call_ended" -> {
            Content.CallEnded(eventId(c["call"]), optional(c["duration"], ::ulong), flag(c["declined"]))
        }

        "want_friend" -> {
            Content.WantFriend(pk(c["pk"]), optional(c["request_message"], ::text), optional(c["nospam"]) { ulong(it).toUInt() })
        }

        "unwant_friend" -> {
            Content.UnwantFriend(pk(c["pk"]))
        }

        "read_up_to" -> {
            Content.ReadUpTo(graph(c["graph"]), eventId(c["event"]), ulong(c["rank"]))
        }

        "friend_request" -> {
            Content.FriendRequest(pk(c["pk"]), text(c["message"]))
        }

        "merge_chat" -> {
            Content.MergeChat(chatOf(c["chat"]), pk(c["bot"]), chatOf(c["into"]), pk(c["into_bot"]), flag(c["merged"]))
        }

        "relay_bot" -> {
            Content.RelayBot(chatOf(c["chat"]), pk(c["bot"]), flag(c["relays"]))
        }

        "fact" -> {
            Content.Fact(subjectOf(c["subject"]), valueOf(c["value"]))
        }

        "want" -> {
            Content.Wish(subjectOf(c["subject"]), valueOf(c["value"]))
        }

        "chat_invite" -> {
            Content.ChatInvite(pk(c["from"]), chatKindOf(c["kind"]), text(c["name"]), bytes(c["invite"]))
        }

        "answer_invite" -> {
            Content.AnswerInvite(eventId(c["invite"]), flag(c["join"]), optional(c["password"], ::text))
        }

        "invite_joined" -> {
            Content.InviteJoined(eventId(c["invite"]), optional(c["chat"], ::chatOf), flag(c["needs_password"]))
        }

        "setting" -> {
            Content.SettingContent(scopeOf(c["scope"]), Kept(settingOf(c["setting"])))
        }

        "clear_setting" -> {
            Content.ClearSetting(scopeOf(c["scope"]), ulong(c["kind"]).toUInt())
        }

        "received_privately" -> {
            Content.ReceivedPrivately(pk(c["from"]), text(c["sender"]), bytes(c["message"]), kindOf(c["kind"]))
        }

        "send_privately" -> {
            Content.SendPrivately(pk(c["to"]), text(c["sender"]), bytes(c["message"]), kindOf(c["kind"]))
        }

        "peer_joined" -> {
            Content.PeerJoined(pk(c["peer"]), text(c["name"]))
        }

        "peer_left" -> {
            Content.PeerLeft(pk(c["peer"]), text(c["name"]))
        }

        "peer_renamed" -> {
            Content.PeerRenamed(pk(c["peer"]), text(c["old"]), text(c["name"]))
        }

        "topic_set" -> {
            Content.TopicSet(optional(c["by"], ::pk), text(c["name"]), text(c["topic"]))
        }

        "title_set" -> {
            Content.TitleSet(optional(c["by"], ::pk), text(c["name"]), text(c["title"]))
        }

        "moderated" -> {
            Content.Moderated(
                optional(c["by"], ::pk),
                text(c["name"]),
                optional(c["peer"], ::pk),
                text(c["peer_name"]),
                optional(c["role"]) { named(roles, Role.entries, it) },
            )
        }

        "refused" -> {
            Content.Refused(eventId(c["event"]), text(c["reason"]))
        }

        "device" -> {
            Content.Device(pk(c["pk"]), text(c["name"]))
        }

        "device_gone" -> {
            Content.DeviceGone(pk(c["pk"]))
        }

        "new_chat" -> {
            Content.NewChat(chatKindOf(c["kind"]), text(c["name"]), named(privacies, Privacy.entries, c["privacy"]))
        }

        "join_chat" -> {
            Content.JoinChat(bytes(c["chat_id"]), optional(c["password"], ::text))
        }

        "invite_to_chat" -> {
            Content.InviteToChat(chatOf(c["chat"]), pk(c["friend"]))
        }

        "chat_joined" -> {
            Content.ChatJoined(eventId(c["intent"]), optional(c["chat"], ::chatOf))
        }

        "push_endpoint" -> {
            Content.PushEndpoint(pk(c["device"]), text(c["url"]), bytes(c["key"]), bytes(c["auth"]), flag(c["preview"]))
        }

        "device_info" -> {
            Content.DeviceInfo(pk(c["device"]), text(c["app"]), text(c["host"]), text(c["os"]), items(c["accounts"]).map(::held))
        }

        else -> {
            error("Not content: $j")
        }
    }
}

private fun contentJson(c: Content): Map<String, Any?> =
    when (c) {
        is Content.Received -> {
            tagged(
                "received",
                obj("from" to c.from?.let(::pkJson), "sender" to c.sender, "message" to hex(c.message), "kind" to kindJson(c.kind)),
            )
        }

        is Content.Send -> {
            tagged("send", obj("sender" to c.sender, "message" to hex(c.message), "kind" to kindJson(c.kind)))
        }

        is Content.Sent -> {
            tagged("sent", obj("intent" to idJson(c.intent)))
        }

        is Content.Delivered -> {
            tagged("delivered", obj("intent" to idJson(c.intent)))
        }

        is Content.Notice -> {
            tagged("notice", obj("text" to c.text))
        }

        is Content.File -> {
            tagged(
                "file",
                obj(
                    "sender" to c.sender,
                    "file_id" to c.fileId?.let(::hex),
                    "name" to c.name,
                    "size" to json(c.size),
                    "incoming" to c.incoming,
                    "blob" to blobJson(c.blob),
                ),
            )
        }

        is Content.FileEnded -> {
            tagged("file_ended", obj("file" to idJson(c.file), "ok" to c.ok, "blob" to blobJson(c.blob)))
        }

        is Content.FileAnswered -> {
            tagged("file_answered", obj("file" to idJson(c.file), "accepted" to c.accepted))
        }

        is Content.CallStarted -> {
            tagged("call", obj("sender" to c.sender, "incoming" to c.incoming, "video" to c.video))
        }

        is Content.CallEnded -> {
            tagged("call_ended", obj("call" to idJson(c.call), "duration" to c.duration?.let(::json), "declined" to c.declined))
        }

        is Content.WantFriend -> {
            tagged(
                "want_friend",
                obj("pk" to pkJson(c.pk), "request_message" to c.requestMessage, "nospam" to c.nospam?.let { json(it.toULong()) }),
            )
        }

        is Content.UnwantFriend -> {
            tagged("unwant_friend", obj("pk" to pkJson(c.pk)))
        }

        is Content.ReadUpTo -> {
            tagged("read_up_to", obj("graph" to graphJson(c.graph), "event" to idJson(c.event), "rank" to json(c.rank)))
        }

        is Content.FriendRequest -> {
            tagged("friend_request", obj("pk" to pkJson(c.pk), "message" to c.message))
        }

        is Content.MergeChat -> {
            tagged(
                "merge_chat",
                obj(
                    "chat" to chatJson(c.chat),
                    "bot" to pkJson(c.bot),
                    "into" to chatJson(c.into),
                    "into_bot" to pkJson(c.intoBot),
                    "merged" to c.merged,
                ),
            )
        }

        is Content.RelayBot -> {
            tagged("relay_bot", obj("chat" to chatJson(c.chat), "bot" to pkJson(c.bot), "relays" to c.relays))
        }

        is Content.Fact -> {
            tagged("fact", obj("subject" to subjectJson(c.subject), "value" to valueJson(c.value)))
        }

        is Content.Wish -> {
            tagged("want", obj("subject" to subjectJson(c.subject), "value" to valueJson(c.value)))
        }

        is Content.ChatInvite -> {
            tagged(
                "chat_invite",
                obj("from" to pkJson(c.from), "kind" to chatKindJson(c.kind), "name" to c.name, "invite" to hex(c.invite)),
            )
        }

        is Content.AnswerInvite -> {
            tagged("answer_invite", obj("invite" to idJson(c.invite), "join" to c.join, "password" to c.password))
        }

        is Content.InviteJoined -> {
            tagged(
                "invite_joined",
                obj("invite" to idJson(c.invite), "chat" to c.chat?.let(::chatJson), "needs_password" to c.needsPassword),
            )
        }

        is Content.SettingContent -> {
            tagged("setting", obj("scope" to scopeJson(c.scope), "setting" to settingJson(c.setting.value)))
        }

        is Content.ClearSetting -> {
            tagged("clear_setting", obj("scope" to scopeJson(c.scope), "kind" to json(c.settingKind.toULong())))
        }

        is Content.ReceivedPrivately -> {
            tagged(
                "received_privately",
                obj("from" to pkJson(c.from), "sender" to c.sender, "message" to hex(c.message), "kind" to kindJson(c.kind)),
            )
        }

        is Content.SendPrivately -> {
            tagged(
                "send_privately",
                obj("to" to pkJson(c.to), "sender" to c.sender, "message" to hex(c.message), "kind" to kindJson(c.kind)),
            )
        }

        is Content.PeerJoined -> {
            tagged("peer_joined", obj("peer" to pkJson(c.peer), "name" to c.name))
        }

        is Content.PeerLeft -> {
            tagged("peer_left", obj("peer" to pkJson(c.peer), "name" to c.name))
        }

        is Content.PeerRenamed -> {
            tagged("peer_renamed", obj("peer" to pkJson(c.peer), "old" to c.old, "name" to c.name))
        }

        is Content.TopicSet -> {
            tagged("topic_set", obj("by" to c.by?.let(::pkJson), "name" to c.name, "topic" to c.topic))
        }

        is Content.TitleSet -> {
            tagged("title_set", obj("by" to c.by?.let(::pkJson), "name" to c.name, "title" to c.title))
        }

        is Content.Moderated -> {
            tagged(
                "moderated",
                obj(
                    "by" to c.by?.let(::pkJson),
                    "name" to c.name,
                    "peer" to c.peer?.let(::pkJson),
                    "peer_name" to c.peerName,
                    "role" to c.role?.let { nameOf(roles, it) },
                ),
            )
        }

        is Content.Refused -> {
            tagged("refused", obj("event" to idJson(c.event), "reason" to c.reason))
        }

        is Content.Device -> {
            tagged("device", obj("pk" to pkJson(c.pk), "name" to c.name))
        }

        is Content.DeviceGone -> {
            tagged("device_gone", obj("pk" to pkJson(c.pk)))
        }

        is Content.NewChat -> {
            tagged("new_chat", obj("kind" to chatKindJson(c.kind), "name" to c.name, "privacy" to nameOf(privacies, c.privacy)))
        }

        is Content.JoinChat -> {
            tagged("join_chat", obj("chat_id" to hex(c.chatId), "password" to c.password))
        }

        is Content.InviteToChat -> {
            tagged("invite_to_chat", obj("chat" to chatJson(c.chat), "friend" to pkJson(c.friend)))
        }

        is Content.ChatJoined -> {
            tagged("chat_joined", obj("intent" to idJson(c.intent), "chat" to c.chat?.let(::chatJson)))
        }

        is Content.PushEndpoint -> {
            tagged(
                "push_endpoint",
                obj(
                    "device" to pkJson(c.device),
                    "url" to c.url,
                    "key" to hex(c.key),
                    "auth" to hex(c.auth),
                    "preview" to c.preview,
                ),
            )
        }

        is Content.DeviceInfo -> {
            tagged(
                "device_info",
                obj("device" to pkJson(c.device), "app" to c.app, "host" to c.host, "os" to c.os, "accounts" to c.accounts.map(::heldJson)),
            )
        }

        is Content.Unknown -> {
            tagged("unknown", json(c.unknownTag))
        }
    }

private fun eventOf(e: Any?): Event =
    Event(graph(e["graph"]), pk(e["author"]), ids(e["parents"]), ulong(e["rank"]), long(e["time"]), contentOf(e["content"]))

private fun eventJson(e: Event): Map<String, Any?> =
    obj(
        "graph" to graphJson(e.graph),
        "author" to pkJson(e.author),
        "parents" to idsJson(e.parents),
        "rank" to json(e.rank),
        "time" to json(e.time),
        "content" to contentJson(e.content),
    )

private fun <T> decoded(
    r: Result<T>,
    f: (T) -> Any?,
): Any? = r.fold(f) { "error" }

private fun messageOf(j: Any?): SessionMessage {
    val (k, m) = variant(j)
    return when (k) {
        "hello" -> {
            SessionMessage.Hello(ulong(m["version"]), ulong(m["features"]))
        }

        "summary" -> {
            SessionMessage.Summary(items(m).map { items(it).let { (g, d) -> graph(g) to HeadsDigest(bytes(d)) } })
        }

        "heads" -> {
            SessionMessage.Heads(graph(m["graph"]), ids(m["heads"]))
        }

        "want" -> {
            SessionMessage.Want(ids(m))
        }

        "events" -> {
            SessionMessage.Events(items(m).map(::bytes))
        }

        "history" -> {
            SessionMessage.History(graph(m["graph"]), ids(m["before"]), ulong(m["limit"]))
        }

        "want_blob" -> {
            SessionMessage.WantBlob(BlobId(bytes(m)))
        }

        "no_blob" -> {
            SessionMessage.NoBlob(BlobId(bytes(m)))
        }

        "facts" -> {
            SessionMessage.Facts(items(m["facts"]).map(::factOf), flag(m["all"]))
        }

        "call" -> {
            SessionMessage.Call(
                pk(m["friend"]),
                when (variant(m["action"]).first) {
                    "connect" -> CallAction.Connect(flag(variant(m["action"]).second["video"]))
                    "hang_up" -> CallAction.HangUp
                    else -> error("Not a call action: $m")
                },
            )
        }

        "read" -> {
            SessionMessage.Read(
                items(m).map { r ->
                    val a = items(r)
                    ReadMark(graph(a[0]), ulong(a[1]), eventId(a[2]))
                },
            )
        }

        else -> {
            error("Not a message: $j")
        }
    }
}

private fun messageJson(m: SessionMessage): Map<String, Any?> =
    when (m) {
        is SessionMessage.Hello -> {
            tagged("hello", obj("version" to json(m.version), "features" to json(m.features)))
        }

        is SessionMessage.Summary -> {
            tagged("summary", m.graphs.map { (g, d) -> listOf(graphJson(g), hex(d.bytes)) })
        }

        is SessionMessage.Heads -> {
            tagged("heads", obj("graph" to graphJson(m.graph), "heads" to idsJson(m.heads)))
        }

        is SessionMessage.Want -> {
            tagged("want", idsJson(m.ids))
        }

        is SessionMessage.Events -> {
            tagged("events", m.events.map(::hex))
        }

        is SessionMessage.History -> {
            tagged("history", obj("graph" to graphJson(m.graph), "before" to idsJson(m.before), "limit" to json(m.limit)))
        }

        is SessionMessage.WantBlob -> {
            tagged("want_blob", hex(m.blob.bytes))
        }

        is SessionMessage.NoBlob -> {
            tagged("no_blob", hex(m.blob.bytes))
        }

        is SessionMessage.Facts -> {
            tagged("facts", obj("facts" to m.facts.map(::factJson), "all" to m.all))
        }

        is SessionMessage.Call -> {
            tagged(
                "call",
                obj(
                    "friend" to pkJson(m.friend),
                    "action" to
                        when (val a = m.action) {
                            is CallAction.Connect -> tagged("connect", obj("video" to a.video))
                            CallAction.HangUp -> "hang_up"
                        },
                ),
            )
        }

        is SessionMessage.Read -> {
            tagged(
                "read",
                m.marks.map { r -> listOf(graphJson(r.graph), json(r.rank), idJson(r.event)) },
            )
        }
    }

/**
 * Serialise replies and inner unordered lists into sorted JSON. Preserve
 * requested order for event replies.
 */
private fun repliesJson(replies: List<SessionMessage>): List<Any?> =
    sorted(
        replies.map { m ->
            when (m) {
                is SessionMessage.Summary -> {
                    tagged("summary", sorted(m.graphs.map { (g, d) -> listOf(graphJson(g), hex(d.bytes)) }))
                }

                is SessionMessage.Heads -> {
                    tagged("heads", obj("graph" to graphJson(m.graph), "heads" to sorted(idsJson(m.heads))))
                }

                is SessionMessage.Want -> {
                    tagged("want", sorted(idsJson(m.ids)))
                }

                is SessionMessage.History -> {
                    tagged(
                        "history",
                        obj("graph" to graphJson(m.graph), "before" to sorted(idsJson(m.before)), "limit" to json(m.limit)),
                    )
                }

                else -> {
                    messageJson(m)
                }
            }
        },
    )

private fun factsJson(f: Facts): List<Any?> = sorted(f.all().map(::factJson))

private fun stateJson(s: AccountState): Map<String, Any?> =
    obj(
        "facts" to factsJson(s.facts),
        "friends" to
            sorted(
                s.friends
                    .filter { (_, f) -> f.wanted || f.request != null }
                    .map { (k, f) -> obj("pk" to pkJson(k), "wanted" to f.wanted, "request" to f.request) },
            ),
        "merges" to
            sorted(
                s.merges.map { (c, m) ->
                    obj("chat" to chatJson(c), "bot" to pkJson(m.bot), "into" to chatJson(m.into), "into_bot" to pkJson(m.intoBot))
                },
            ),
        "relay_bots" to sorted(s.relayBots.map { (c, b) -> obj("chat" to chatJson(c), "bot" to pkJson(b)) }),
        "read" to
            sorted(s.read.map { (g, ri) -> obj("graph" to graphJson(g), "rank" to json(ri.first), "event" to idJson(ri.second)) }),
        "settings" to
            sorted(
                s.settings.flatMap { (sc, kinds) ->
                    kinds.map { (k, v) ->
                        obj(
                            "scope" to scopeJson(sc),
                            "kind" to json(k),
                            "setting" to settingJson(v.value),
                            "bytes" to v.bytes?.let(::hex),
                        )
                    }
                },
            ),
        "invites" to
            sorted(
                s.invites.map { (i, v) ->
                    obj(
                        "invite" to idJson(i),
                        "from" to pkJson(v.from),
                        "kind" to chatKindJson(v.kind),
                        "name" to v.name,
                        "status" to
                            when (v.status) {
                                InviteStatus.Pending -> "pending"
                                InviteStatus.Joining -> "joining"
                                is InviteStatus.Joined -> "joined"
                                is InviteStatus.Failed -> "failed"
                                InviteStatus.Declined -> "declined"
                            },
                        "chat" to v.chat?.let(::chatJson),
                        "needs_password" to (v.status == InviteStatus.Failed(true)),
                    )
                },
            ),
        "devices" to sorted(s.devices.map { (k, n) -> obj("pk" to pkJson(k), "name" to n) }),
        "push_endpoints" to
            sorted(
                s.pushEndpoints.map { (k, e) ->
                    obj(
                        "device" to pkJson(k),
                        "url" to e.url,
                        "key" to hex(e.key),
                        "auth" to hex(e.auth),
                        "preview" to e.preview,
                    )
                },
            ),
        "device_infos" to
            sorted(
                s.deviceInfos.map { (k, i) ->
                    obj("device" to pkJson(k), "app" to i.app, "host" to i.host, "os" to i.os, "accounts" to i.accounts.map(::heldJson))
                },
            ),
        "chats_joined" to sorted(s.chats.map { (i, c) -> obj("intent" to idJson(i), "chat" to c?.let(::chatJson)) }),
    )

private fun countsJson(s: EventStore): List<Any?> =
    sorted(
        s.graphIds.map { g ->
            obj(
                "graph" to graphJson(g),
                "count" to json(s.countIn(g).toLong()),
            )
        },
    )

// Labels

private class Labels(
    val labels: Map<String, Any?>,
) {
    fun resolve(v: Any?): Any? =
        when (v) {
            is String -> {
                labels[v] ?: run {
                    require(v.isEmpty() || v[0] !in "%&$@#") { "No label $v" }
                    v
                }
            }

            is List<*> -> {
                v.map(::resolve)
            }

            is Map<*, *> -> {
                v.mapValues { resolve(it.value) }
            }

            else -> {
                v
            }
        }

    fun withEvent(
        label: String,
        bytes: Bytes,
    ): Labels = Labels(labels + mapOf("@$label" to idJson(EventId.of(bytes)), "#$label" to hex(bytes)))

    companion object {
        fun of(file: Any?): Labels {
            fun table(k: String): Map<*, *> = file[k] as? Map<*, *> ?: emptyMap<String, Any?>()
            var m = mapOf<String, Any?>()
            for ((k, v) in table("keys")) m = m + ("%$k" to Labels(m).resolve(v))
            for ((k, v) in table("chats")) m = m + ("&$k" to Labels(m).resolve(v))
            for ((k, v) in table("graphs")) {
                val (kind, x) = variant(Labels(m).resolve(v))
                val g =
                    when (kind) {
                        "account" -> GraphId.account(pk(x))
                        "friend" -> items(x).let { (a, b) -> GraphId.friend(pk(a), pk(b)) }
                        "group" -> GraphId.chat(ChatId.Group(bytes(x)))
                        "conference" -> GraphId.chat(ChatId.Conference(bytes(x)))
                        else -> error("Not a graph: $v")
                    }
                m = m + ("$$k" to graphJson(g))
            }
            return Labels(m)
        }
    }
}

/** This pool stores labelled events and maps named event chains. */
private class Pool {
    val events = mutableListOf<Pair<String, Bytes>>()
    val chains = mutableMapOf<String, List<String>>()

    fun bytesOf(label: String): List<Bytes> =
        chains[label]?.flatMap(::bytesOf)
            ?: listOf(events.firstOrNull { it.first == label }?.second ?: error("No event $label"))

    fun store(labels: Any?): EventStore = EventStore().also { s -> items(labels).flatMap { bytesOf(text(it)) }.forEach { s.insert(it) } }
}

/** Check the bytes given for each event, and add the labels. */
private fun pool(
    c: Check,
    labels0: Labels,
    defaults: Any?,
    testCase: Any?,
): Pair<Pool, Labels> {
    val p = Pool()
    var labels = labels0
    val ranks = HashMap<EventId, ULong>()
    for (entry in items(testCase["events"])) {
        val merged = (defaults as? Map<*, *>).orEmpty() + (entry as Map<*, *>)
        when {
            entry["raw"] != null -> {
                val label = text(entry["label"])
                val bs = bytes(entry["raw"])
                p.events.add(label to bs)
                labels = labels.withEvent(label, bs)
            }

            entry["chain"] is String -> {
                val name = text(entry["chain"])
                val resolved = labels.resolve(merged)
                var parent = (entry["after"] as? String)?.let { p.bytesOf(it).firstOrNull() }?.let(EventId::of)
                val members = mutableListOf<String>()
                for (i in 0 until long(entry["count"]).toInt()) {
                    val e =
                        Event(
                            graph(resolved["graph"]),
                            pk(resolved["author"]),
                            listOfNotNull(parent),
                            parent?.let { ranks.getValue(it) + 1u } ?: 0u,
                            i.toLong(),
                            Content.Notice(i.toString()),
                        )
                    val bs = e.encode()
                    val label = "$name$i"
                    p.events.add(label to bs)
                    members.add(label)
                    labels = labels.withEvent(label, bs)
                    parent = EventId.of(bs)
                    ranks[parent] = e.rank
                }
                p.chains[name] = members
            }

            else -> {
                val resolved = labels.resolve(merged)
                val parents = ids(resolved["parents"])
                val rank = resolved["rank"]?.let(::ulong) ?: (parents.mapNotNull { ranks[it] }.maxOrNull()?.plus(1u) ?: 0u)
                val e =
                    Event(
                        graph(resolved["graph"]),
                        pk(resolved["author"]),
                        parents,
                        rank,
                        long(resolved["time"]),
                        contentOf(resolved["content"]),
                    )
                val bs = e.encode()
                val label = text(entry["label"])
                c.check("$label: bytes", entry["bytes"], hex(bs))
                p.events.add(label to bs)
                labels = labels.withEvent(label, bs)
                ranks[EventId.of(bs)] = rank
            }
        }
    }
    return p to labels
}

private fun list(
    file: Any?,
    k: String,
): List<Any?> = items(file[k])

private fun named(c: Any?): String = text(c["name"])

// The files

private fun codec(file: Any?): List<Case> =
    list(file, "ids").map { c -> named(c) to { ch: Check -> ch.check("id", c["id"], hex(idOf(variant(c["of"])))) } } +
        list(file, "events").map { c ->
            named(c) to { ch: Check ->
                val encoded = eventOf(c["event"]).encode()
                ch.check("bytes", c["bytes"], hex(encoded))
                ch.check("id", c["id"], idJson(EventId.of(encoded)))
                ch.check("decoded", c["event"], decoded(Event.decode(bytes(c["bytes"])), ::eventJson))
            }
        } +
        list(file, "event_decodings").map { c ->
            named(c) to { ch: Check -> ch.check("event", c["event"], decoded(Event.decode(bytes(c["bytes"])), ::eventJson)) }
        } +
        list(file, "messages").map { c ->
            named(c) to { ch: Check ->
                ch.check("bytes", c["bytes"], hex(messageOf(c["message"]).encode()))
                ch.check("decoded", c["message"], decodedMessage(c["bytes"]))
            }
        } +
        list(file, "message_decodings").map { c ->
            named(c) to { ch: Check -> ch.check("message", c["message"], decodedMessage(c["bytes"])) }
        } +
        list(file, "packets").map { c ->
            named(c) to { ch: Check -> ch.check("packets", c["packets"], Frame.frames(bytes(c["message"])).map(::hex)) }
        } +
        list(file, "reassembly").map { c ->
            named(c) to { ch: Check ->
                val r = Frame.Reassembler()
                ch.check("results", c["results"], items(c["packets"]).map { decoded(r.push(bytes(it))) { m -> m?.let(::hex) } })
            }
        } +
        list(file, "setting_edits").map { c ->
            named(c) to { ch: Check ->
                val old = decodeKept(bytes(c["setting"]))
                ch.check("bytes", c["bytes"], old.with(settingOf(c["value"])).bytes?.let(::hex))
            }
        } +
        list(file, "pairing").map { c ->
            named(c) to { ch: Check ->
                val link = PairingLink.parse(text(c["link"]))
                ch.check("address", c["address"], link?.address?.lowercase())
                ch.check("code", c["code"], link?.code)
                ch.check("request", c["request"], link?.requestMessage)
            }
        }

private fun idOf(v: Pair<String, Any?>): Bytes =
    when (v.first) {
        "account" -> GraphId.account(pk(v.second)).bytes
        "friend" -> items(v.second).let { (a, b) -> GraphId.friend(pk(a), pk(b)).bytes }
        "group" -> GraphId.chat(ChatId.Group(bytes(v.second))).bytes
        "conference" -> GraphId.chat(ChatId.Conference(bytes(v.second))).bytes
        "blob" -> BlobId.of(bytes(v.second)).bytes
        "heads" -> HeadsDigest.of(ids(v.second)).bytes
        else -> error("Not an ID: $v")
    }

private fun decodedMessage(v: Any?): Any? = decoded(SessionMessage.decode(bytes(v))) { m -> m?.let(::messageJson) }

/** Wrap setting bytes in a dummy event and decode. */
private fun decodeKept(bs: Bytes): Kept {
    val zero = Bytes.repeat(0, 32)
    val event =
        Event(GraphId(zero), PublicKey(zero), emptyList(), 0u, 0, Content.SettingContent(Scope.Account, Kept(Setting.Unknown(0u), bs)))
    val content = Event.decode(event.encode()).getOrThrow().content
    return (content as Content.SettingContent).setting
}

private fun state(file: Any?): List<Case> {
    val base = Labels.of(file)
    val defaults = file["defaults"]
    val account = graph(base.resolve(defaults["graph"]))
    return list(file, "account_states").map { c ->
        named(c) to { ch: Check ->
            val (p, labels) = pool(ch, base, defaults, c)

            fun fold(events: List<Bytes>): Any? =
                stateJson(AccountState.of(account, EventStore().also { s -> events.forEach { s.insert(it) } }))
            val now = fold(p.events.map { it.second })
            ch.check("state, from the events reversed", now, fold(p.events.map { it.second }.reversed()))
            ch.check("state", labels.resolve(c["state"]), now)
        }
    } +
        list(file, "live_facts").map { c ->
            named(c) to { ch: Check ->
                val facts = Facts()
                items(base.resolve(c["before"])).map(::factOf).forEach { (s, v) -> facts.set(s, v) }
                facts.update(items(base.resolve(c["update"])).map(::factOf))
                ch.check("after", base.resolve(c["after"]), factsJson(facts))
            }
        }
}

private fun store(file: Any?): List<Case> {
    val base = Labels.of(file)
    val defaults = file["defaults"]
    return list(file, "stores").map { c ->
        named(c) to { ch: Check ->
            val (p, labels) = pool(ch, base, defaults, c)
            val s = EventStore()
            val results = items(c["inserts"]).flatMap { p.bytesOf(text(it)) }.map { s.insert(it).isSuccess }
            ch.check("results", c["results"], results)
            ch.check(
                "graphs",
                labels.resolve(c["graphs"]),
                sorted(
                    s.graphIds.map { g ->
                        obj(
                            "graph" to graphJson(g),
                            "heads" to sorted(s.headsOf(g).map(::idJson)),
                            "frontier" to sorted(s.frontier(g).map { idJson(it.first) }),
                            "count" to json(s.countIn(g).toLong()),
                        )
                    },
                ),
            )
            if (c["display"] is List<*>) {
                ch.check(
                    "display_order",
                    labels.resolve(c["display_order"]),
                    items(labels.resolve(c["display"])).map { g -> idsJson(s.displayOrder(graph(g)).map { it.first }) },
                )
            }
        }
    }
}

/**
 * Exchange session messages between [home] and [replica] until neither side
 * replies. Return false if the exchange exceeds [MAX_ROUNDS].
 */
private fun converse(
    home: EventStore,
    replica: Replica,
    start: List<SessionMessage>,
): Boolean {
    var toReplica = start
    repeat(MAX_ROUNDS) {
        if (toReplica.isEmpty()) return true
        val next = mutableListOf<SessionMessage>()
        for (message in toReplica) {
            for (reply in replica.received(message)) {
                if (reply is SessionMessage.Events) reply.events.forEach { home.insert(it) } else next.addAll(Session.answer(home, reply))
            }
        }
        toReplica = next
    }
    return toReplica.isEmpty()
}

private fun session(file: Any?): List<Case> {
    val base = Labels.of(file)
    val defaults = file["defaults"]
    val results = setOf("replies", "event", "push", "replica", "home", "caught_up", "read")

    fun readMarksJson(rep: Replica): List<Any?> =
        sorted(rep.readMarks.entries.map { (g, v) -> listOf(graphJson(g), json(v.first), idJson(v.second)) })
    return list(file, "answers").map { c ->
        named(c) to { ch: Check ->
            val (p, labels) = pool(ch, base, defaults, c)
            val s = p.store(c["store"])
            val message = if (c["message"] == "summary") Session.summary(s) else messageOf(labels.resolve(c["message"]))
            ch.check("replies", labels.resolve(c["replies"]), repliesJson(Session.answer(s, message)))
        }
    } +
        list(file, "replicas").map { c ->
            named(c) to { ch: Check ->
                val (p, labels0) = pool(ch, base, defaults, c)
                var labels = labels0
                val home = p.store(c["home_store"])
                val replica = Replica.of(pk(labels.resolve(c["device"])), pk(labels.resolve(c["home"])), EventStore())
                items(c["steps"]).forEachIndexed { n, step ->
                    val (action, spec) =
                        (step as Map<*, *>)
                            .entries
                            .filter { it.key !in results }
                            .singleOrNull()
                            ?.let { it.key as String to it.value }
                            ?: error("Not a step: $step")
                    val what = "step ${n + 1}, $action"
                    when (action) {
                        "receive" -> {
                            val replies = replica.received(messageOf(labels.resolve(spec)))
                            ch.check("$what: replies", labels.resolve(step["replies"]), repliesJson(replies))
                            ch.check("$what: caught up", step["caught_up"], replica.caughtUp)
                            if (step["read"] != null) {
                                ch.check("$what: read", labels.resolve(step["read"]), readMarksJson(replica))
                            }
                        }

                        "mark_read" -> {
                            val a = items(labels.resolve(spec))
                            val pushed = replica.markRead(ReadMark(graph(a[0]), ulong(a[1]), eventId(a[2])))
                            ch.check("$what: push", labels.resolve(step["push"]), repliesJson(pushed))
                            ch.check("$what: read", labels.resolve(step["read"]), readMarksJson(replica))
                        }

                        "offline" -> {
                            replica.offline()
                        }

                        "home_add" -> {
                            items(spec).flatMap { p.bytesOf(text(it)) }.forEach { home.insert(it) }
                        }

                        "author" -> {
                            val a = labels.resolve(spec)
                            val (_, bs, pushed) = replica.author(graph(a["graph"]), long(a["time"]), contentOf(a["content"]))
                            labels = labels.withEvent(text(a["label"]), bs)
                            pushed.filterIsInstance<SessionMessage.Events>().flatMap { it.events }.forEach { home.insert(it) }
                            ch.check("$what: event", labels.resolve(step["event"]), decoded(Event.decode(bs), ::eventJson))
                            ch.check("$what: push", labels.resolve(step["push"]), repliesJson(pushed))
                        }

                        "converse" -> {
                            val start =
                                if (spec == "session") {
                                    listOf(SessionMessage.hello, Session.summary(home))
                                } else {
                                    items(labels.resolve(spec)).map(::messageOf)
                                }
                            if (!converse(home, replica, start)) {
                                ch.check("$what: the session never ends", null, true)
                            } else {
                                ch.check("$what: replica", labels.resolve(step["replica"]), countsJson(replica.kept!!))
                                ch.check("$what: home", labels.resolve(step["home"]), countsJson(home))
                                ch.check("$what: caught up", step["caught_up"], replica.caughtUp)
                            }
                        }

                        else -> {
                            error("Not a step: $action")
                        }
                    }
                }
            }
        }
}
