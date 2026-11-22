package chat.tox.ktox

import chat.tox.sync.Bytes
import chat.tox.sync.PublicKey
import im.tox.tox4j.core.enums.ToxConnection
import im.tox.tox4j.core.enums.ToxGroupPrivacyState
import im.tox.tox4j.core.enums.ToxGroupRole
import im.tox.tox4j.core.enums.ToxUserStatus
import java.io.File

/** Byte length of Tox keys and chat IDs. */
const val PUBLIC_KEY_SIZE = 32

/** A key or chat ID of [PUBLIC_KEY_SIZE] bytes. */
sealed interface Key {
    val bytes: Bytes

    /** The key in upper-case hex. The store and the UI use this form. */
    val hex: String get() = bytes.toByteArray().hex()

    /** The start of [hex], shown where a name is missing. */
    val short: String get() = hex.take(SHORT_KEY)
}

/** A Tox public key (of a friend, a group peer or a device). */
sealed interface ToxKey : Key {
    val pk: PublicKey get() = PublicKey(bytes)
}

/** Make keys of type [K]. */
abstract class Keys<K : Key>(
    private val make: (Bytes) -> K,
) {
    /** Get the key with these bytes. Throws if the size isn't [PUBLIC_KEY_SIZE]. */
    fun of(bytes: Bytes): K = make(bytes)

    fun of(bytes: ByteArray): K = make(Bytes.of(bytes))

    /** Parse [hex] as a key. Return `null` if [hex] isn't [PUBLIC_KEY_SIZE] bytes of hex. */
    fun parse(hex: String): K? = Bytes.fromHex(hex)?.takeIf { it.size == PUBLIC_KEY_SIZE }?.let(make)
}

/** Make Tox public keys of type [K]. */
abstract class ToxKeys<K : ToxKey>(
    make: (Bytes) -> K,
) : Keys<K>(make) {
    fun of(pk: PublicKey): K = of(pk.bytes)
}

/** The key of a friend or group chat. */
sealed interface ChatKey : Key

/** A friend's public key. It's also the friend's ID in the store and the UI. */
@JvmInline
value class FriendKey private constructor(
    override val bytes: Bytes,
) : ChatKey,
    ToxKey {
    init {
        require(bytes.size == PUBLIC_KEY_SIZE)
    }

    companion object : ToxKeys<FriendKey>(::FriendKey)
}

/** The public key of a group peer. This is not the same key as the peer's friend key. */
@JvmInline
value class PeerKey private constructor(
    override val bytes: Bytes,
) : ToxKey {
    init {
        require(bytes.size == PUBLIC_KEY_SIZE)
    }

    companion object : ToxKeys<PeerKey>(::PeerKey)
}

/** The public key of an account device. */
@JvmInline
value class DeviceKey private constructor(
    override val bytes: Bytes,
) : ToxKey {
    init {
        require(bytes.size == PUBLIC_KEY_SIZE)
    }

    companion object : ToxKeys<DeviceKey>(::DeviceKey)
}

/** The row ID of a message in the store. */
@JvmInline
value class MessageId(
    val value: Long,
)

/** The row ID of a group message in the store. Group messages are stored apart from friend messages. */
@JvmInline
value class GroupMessageId(
    val value: Long,
)

/** A bootstrap node. */
internal data class Node(
    val host: String,
    val port: Int,
    val tcpPorts: List<Int>,
    val key: String,
)

/** A picture file and its hash. The hash changes when the picture changes, even if the file name stays the same. */
data class Picture(
    val file: File,
    val hash: String,
)

data class Profile(
    val address: String = "",
    val name: String = "",
    val statusMessage: String = "",
    val status: ToxUserStatus = ToxUserStatus.NONE,
    val connection: ToxConnection = ToxConnection.NONE,
    val avatar: Picture? = null,
)

/**
 * Notifications are muted until [until] (ms since the epoch), or forever if [until] is `null`. If [mentions] is true,
 * we still notify for group messages that name us or are private to us.
 */
data class Mute(
    val until: Long?,
    val mentions: Boolean,
) {
    fun active(now: Long): Boolean = until == null || until > now
}

/** Return true if the mute is set and hasn't run out. */
fun Mute?.on(now: Long): Boolean = this?.active(now) == true

/** Unsent text in a chat. */
data class Draft(
    val text: String = "",
    val reply: Reply? = null,
    /** The recipient of a private draft in a group. If `null`, the message goes to everyone. */
    val to: Recipient? = null,
)

/** The recipient of a private message in a group. [key] is their key in that group. */
data class Recipient(
    val key: PeerKey,
    val name: String,
)

/** The author name and text of a message being answered. */
data class Reply(
    val name: String,
    val text: String,
) {
    /** Build the reply message: the quote, then [answer]. */
    fun message(answer: String): String = quoted(text) + "\n" + answer
}

/** Put `> ` before each line of [text]. */
fun quoted(text: String): String = text.split('\n').joinToString("\n") { "> $it" }

data class Friend(
    val key: FriendKey,
    val name: String,
    val statusMessage: String,
    val status: ToxUserStatus,
    val connection: ToxConnection,
    val typing: Boolean,
    val unread: Int,
    val last: Message?,
    val avatar: Picture?,
    val mute: Mute? = null,
    val draft: Draft = Draft(),
    /** Custom friend nickname. This replaces [name] in the UI when set. */
    val nickname: String = "",
    /** If true, we only show the size of the text after a zero byte in a message. */
    val hideAfterZero: Boolean = false,
    /** If true, we send pictures from the camera or the gallery to this friend as QOI. */
    val picturesAsQoi: Boolean = false,
    /** When the friend was last online, in ms since the epoch. Null if we don't know. */
    val lastOnline: Long? = null,
) {
    val displayName: String get() = nickname.ifEmpty { name.ifEmpty { key.short } }
    val online: Boolean get() = connection != ToxConnection.NONE
}

data class FriendRequest(
    val key: FriendKey,
    val message: String,
    val time: Long,
)

data class Message(
    val id: MessageId,
    val friend: FriendKey,
    val outgoing: Boolean,
    val action: Boolean,
    val text: String,
    val time: Long,
    /** True if the friend got the message. Incoming messages are always delivered. */
    val delivered: Boolean,
    /** A file instead of text. */
    val file: FileTransfer? = null,
    /** A call instead of text. [outgoing] says who called. */
    val call: CallNote? = null,
    /** The reason the home gave for refusing to send this. */
    val refused: String? = null,
    /** On a linked profile, true once the home has sent the message. */
    val sent: Boolean = false,
)

/** Get the message as one line, for lists and notifications. [hideAfterZero] hides the rest after a zero byte. */
fun Message.preview(hideAfterZero: Boolean): String =
    when {
        file != null -> "📎 ${file.name}"
        call != null -> "${if (call.video) "📹" else "📞"} ${callText()}"
        else -> previewText(text, hideAfterZero)
    }

/** Get the [text] of a message as one line, without quoted lines. A location shows as "Location". */
fun previewText(
    text: String,
    hideAfterZero: Boolean,
): String = if (location(text) != null) "📍 Location" else shownText(unquoted(text), hideAfterZero)

/** Get the text for a call in a chat, e.g. "Call, 3:21" or "Missed call". */
fun Message.callText(): String {
    val call = call ?: return text
    val what = if (call.video) "Video call" else "Call"
    return when (call.outcome) {
        CallOutcome.ANSWERED -> "$what, ${duration(call.seconds)}"
        CallOutcome.MISSED -> if (outgoing) "$what, not answered" else "Missed ${what.lowercase()}"
        CallOutcome.DECLINED -> if (outgoing) "$what, declined" else "Declined ${what.lowercase()}"
    }
}

/** Format a call length in seconds as 0:42, 3:21 or 1:02:03. */
fun duration(seconds: Long): String =
    if (seconds >= 3600) {
        "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
    } else {
        "%d:%02d".format(seconds / 60, seconds % 60)
    }

data class CallNote(
    val video: Boolean,
    val outcome: CallOutcome,
    /** Call duration in seconds when answered. */
    val seconds: Long,
)

/** The outcome of a call. The store has these numbers, so don't change them. */
enum class CallOutcome(
    val value: Int,
) {
    ANSWERED(0),

    /**
     * Nobody answered, because the caller hung up or another call was active.
     */
    MISSED(1),

    DECLINED(2),
    ;

    companion object {
        fun of(value: Int) = entries.first { it.value == value }
    }
}

/** The audio output for a call on a phone. */
enum class AudioOutput {
    EARPIECE,

    SPEAKER,

    /** A headset or headphones on a wire, or on USB. */
    WIRED,
    BLUETOOTH,
}

/** The current call. There can only be one at a time. */
data class Call(
    val friend: FriendKey,
    /** True if we called. An incoming call rings until the user answers. */
    val outgoing: Boolean,
    /** True if it was a video call when it started ringing. */
    val videoCall: Boolean,
    /** True once both sides are in the call. [started] says since when. */
    val answered: Boolean = false,
    val started: Long = 0,
    /** Whether the friend sends audio and video. While the call rings, this is what they offered. */
    val friendAudio: Boolean = true,
    val friendVideo: Boolean = false,
    val muted: Boolean = false,
    /** True if we send video. */
    val video: Boolean = false,
    val frontCamera: Boolean = true,
    val output: AudioOutput = AudioOutput.EARPIECE,
    /** Local error message for the user such as a missing microphone. */
    val problem: String? = null,
    /** On a home, true if another device of the account has the call. */
    val onDevice: Boolean = false,
) {
    val ringing: Boolean get() = !answered
}

/** True if the chat can show the file as a picture. */
val FileTransfer.isImage: Boolean get() = name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "qoi")

/** The state of a file transfer. The store has these numbers, so don't change them. */
enum class FileState(
    val value: Int,
) {
    /** Offered and not accepted yet. */
    OFFERED(0),

    /** Accepted. The file is moving, or waits for the friend to come back online. */
    ACTIVE(1),
    DONE(2),
    CANCELLED(3),

    /** Paused by us after accepting. It waits for [ToxClient.resumeFile]. */
    PAUSED(4),
    ;

    companion object {
        fun of(value: Int) = entries.first { it.value == value }
    }
}

data class FileTransfer(
    val name: String,
    val size: Long,
    val state: FileState,
    /** The number of bytes sent or received. */
    val done: Long,
    /** Local copy on this device. An incoming file contains only received bytes. */
    val file: File,
)

/** A profile's network options for toxcore. Changing one restarts Tox. */
data class Settings(
    val udp: Boolean = true,
    val ipv6: Boolean = true,
    val localDiscovery: Boolean = true,
    /** A proxy for all Tox traffic. With a proxy, Tox only uses TCP. */
    val proxy: Proxy? = null,
    /** Custom bootstrap node list (host, port and DHT key per line). */
    val nodes: String = "",
) {
    /** The nodes in [nodes]. Lines that don't parse are skipped. */
    internal val ownNodes: List<Node>
        get() =
            nodes.lines().mapNotNull { line ->
                val (host, port, key) = line.trim().split(Regex("\\s+")).takeIf { it.size == 3 } ?: return@mapNotNull null
                val number = port.toIntOrNull()?.takeIf { it in 1..MAX_PORT } ?: return@mapNotNull null
                key
                    .takeIf { it.length == DHT_KEY_HEX && it.all { c -> c.isDigit() || c.uppercaseChar() in 'A'..'F' } }
                    ?.let { Node(host, number, emptyList(), it.uppercase()) }
            }
}

/** The protocol of a [Settings.proxy]. The store has these names, so don't change them. */
enum class ProxyKind(
    val stored: String,
) {
    SOCKS5("socks5"),
    HTTP("http"),
}

data class Proxy(
    val kind: ProxyKind,
    val host: String,
    val port: Int,
)

const val MAX_PORT = 65535

/** The length of a DHT key in hex. */
private const val DHT_KEY_HEX = 64

data class ClientState(
    val profile: Profile = Profile(),
    val friends: List<Friend> = emptyList(),
    val requests: List<FriendRequest> = emptyList(),
    val settings: Settings = Settings(),
    /** Bytes done for the files being sent or received now. This is newer than [FileTransfer.done]. */
    val progress: Map<MessageId, Long> = emptyMap(),
    /** The same as [progress], for the files of the open group. */
    val groupProgress: Map<GroupMessageId, Long> = emptyMap(),
    val groups: List<Group> = emptyList(),
    val invites: List<GroupInvite> = emptyList(),
    val open: OpenChat? = null,
    val call: Call? = null,
    /** Maximum file size in bytes to auto-accept from friends. Set 0 to disable. */
    val autoAccept: Long = DEFAULT_AUTO_ACCEPT,
    /** True if we can't read the data of this profile because we don't have the key. */
    val locked: Boolean = false,
    /** Set for a linked profile. The account runs on another device. */
    val linked: Linked? = null,
    /** The devices of the account. The home is one of them. */
    val devices: List<Device> = emptyList(),
    /** True once we have read the chats from disk. Before that, an empty chat list doesn't mean a new profile. */
    val loaded: Boolean = false,
) {
    val chat: Chat? get() = open as? Chat
    val groupChat: GroupChat? get() = open as? GroupChat
}

const val DEFAULT_AUTO_ACCEPT = 4L * 1024 * 1024

/** The default number of messages to search back for the original of a quote. */
const val DEFAULT_QUOTE_SEARCH = 100

/** Count the unread messages of chats that aren't muted now. */
fun ClientState.unreadNotMuted(now: Long): Int =
    friends.filter { !it.mute.on(now) }.sumOf { it.unread } + groups.filter { !it.mute.on(now) }.sumOf { it.unread }

/** The chat on screen. Messages are oldest first. */
sealed interface OpenChat {
    val key: ChatKey
    val messageCount: Int
    val hasOlder: Boolean
}

data class Chat(
    val friend: FriendKey,
    val messages: List<Message>,
    override val hasOlder: Boolean,
) : OpenChat {
    override val key get() = friend
    override val messageCount get() = messages.size
}

/** How much of a key the UI shows where a name is missing. */
const val SHORT_KEY = 8

/** A group's chat ID. It's also the group's ID in the store and the UI. */
@JvmInline
value class GroupId private constructor(
    override val bytes: Bytes,
) : ChatKey {
    init {
        require(bytes.size == PUBLIC_KEY_SIZE)
    }

    companion object : Keys<GroupId>(::GroupId)
}

/** A peer in a group. Their key is only used in this group. */
data class Peer(
    val key: PeerKey,
    val name: String,
    val role: ToxGroupRole,
    val status: ToxUserStatus,
    val self: Boolean,
) {
    val displayName: String get() = name.ifEmpty { key.short }
}

/** The order of the people in a group: us first, then by role, then by name. */
val peerOrder: Comparator<Peer> = compareByDescending<Peer> { it.self }.thenBy { it.role.ordinal }.thenBy { it.displayName.lowercase() }

/** The kind of a group: an NGC group or an older conference. The store has these numbers, so don't change them. */
enum class GroupKind(
    val value: Int,
) {
    GROUP(0),
    CONFERENCE(1),

    /** A conference with calls. We only take part by text. */
    AUDIO_CONFERENCE(2),
    ;

    val conference: Boolean get() = this != GROUP

    companion object {
        fun of(value: Int) = entries.first { it.value == value }
    }
}

data class Group(
    val id: GroupId,
    val name: String,
    val topic: String,
    val privacy: ToxGroupPrivacyState,
    /** True while we're in the group. False while joining, or after losing the connection. */
    val connected: Boolean,
    /** Everyone in the group (us too), in [peerOrder]. */
    val peers: List<Peer>,
    val selfRole: ToxGroupRole,
    val password: String,
    val peerLimit: Int,
    val topicLocked: Boolean,
    val unread: Int,
    val last: GroupMessage?,
    /** If joining failed, this says why. */
    val problem: String?,
    val mute: Mute? = null,
    val draft: Draft = Draft(),
    val kind: GroupKind = GroupKind.GROUP,
    /** The key of the relay bot peer. The relay bot sends other people's messages as `<name> text`. */
    val relayBot: PeerKey? = null,
    /** The keys of ignored members. Their messages don't show. */
    val ignored: Set<PeerKey> = emptySet(),
) {
    val displayName: String get() = name.ifEmpty { id.short }
    val moderator: Boolean get() = selfRole == ToxGroupRole.FOUNDER || selfRole == ToxGroupRole.MODERATOR
    val canSetTopic: Boolean get() = moderator || (!topicLocked && selfRole != ToxGroupRole.OBSERVER)
}

data class GroupMessage(
    val id: GroupMessageId,
    val group: GroupId,
    /** This is `null` for an incoming file from an unknown sender. */
    val peerKey: PeerKey?,
    val peerName: String,
    val outgoing: Boolean,
    val action: Boolean,
    val private: Boolean,
    val text: String,
    val time: Long,
    /** For our own message, true if toxcore accepted it. Groups have no receipts. */
    val sent: Boolean,
    /** The recipient of an outgoing private message. */
    val to: Recipient? = null,
    /** A file shared in the group instead of text. */
    val file: FileTransfer? = null,
    /** The reason the home gave for refusing to send this. */
    val refused: String? = null,
)

/** Relayed message with relay bot sender name and text. */
data class Relayed(
    val name: String,
    val text: String,
)

/** Get the sender name and text of [message] for display. Relayed messages show the name from the relay bot. */
fun Group.said(message: GroupMessage): Relayed =
    relayed(message) ?: Relayed(message.peerName.ifEmpty { message.peerKey?.short.orEmpty() }, message.text)

/**
 * Parse [message] as relayed by the group's relay bot. Return `null` if the bot didn't relay it. We use the peer
 * names to find the end of a relayed name that has `> ` in it.
 */
fun Group.relayed(message: GroupMessage): Relayed? =
    if (message.outgoing || relayBot == null || message.peerKey != relayBot) {
        null
    } else {
        relayed(peers.filter { it.key != relayBot }.map { it.name }, message.text)
    }

data class GroupInvite(
    val friend: FriendKey,
    val name: String,
    /** The invite data from toxcore, in hex. We need it to accept the invite. */
    val data: String,
    val time: Long,
    val kind: GroupKind = GroupKind.GROUP,
)

data class GroupChat(
    val group: GroupId,
    val messages: List<GroupMessage>,
    override val hasOlder: Boolean,
) : OpenChat {
    override val key get() = group
    override val messageCount get() = messages.size
}
