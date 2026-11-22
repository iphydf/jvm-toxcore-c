package chat.tox.ktox

import im.tox.tox4j.core.enums.ToxConnection
import im.tox.tox4j.core.enums.ToxGroupPrivacyState
import im.tox.tox4j.core.enums.ToxGroupRole
import im.tox.tox4j.core.enums.ToxUserStatus
import java.io.File

/** A friend's public key in hex, which names them in the store and the UI. */
@JvmInline
value class FriendKey(
    val hex: String,
)

/** A message's row in the store. */
@JvmInline
value class MessageId(
    val value: Long,
)

/** A bootstrap node: its UDP port, its TCP relay ports and its DHT key. */
internal data class Node(
    val host: String,
    val port: Int,
    val tcpPorts: List<Int>,
    val key: String,
)

/** A picture file and its hash, which changes when the picture does. */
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
 * No notifications until [until] (ms since the epoch), or for good if it's null. With [mentions], a group's
 * messages that name us, or are for us alone, still notify.
 */
data class Mute(
    val until: Long?,
    val mentions: Boolean,
) {
    fun active(now: Long): Boolean = until == null || until > now
}

/** Whether there's a mute and it hasn't run out. */
fun Mute?.on(now: Long): Boolean = this?.active(now) == true

/** Unsent text in a chat, with the message being answered. */
data class Draft(
    val text: String = "",
    val reply: Reply? = null,
    /** The recipient of a private draft in a group. Null for everyone. */
    val to: Recipient? = null,
)

/** A private message recipient in a group, by their key in that group. */
data class Recipient(
    val key: String,
    val name: String,
)

/** The author name and text of a message being answered. */
data class Reply(
    val name: String,
    val text: String,
) {
    /** The message that answers it with [answer]: the quote, then the answer. */
    fun message(answer: String): String = quoted(text) + "\n" + answer
}

/** [text] as Tox clients quote it: each line after "> ". */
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
    /** A local name for the friend, shown over their own name. */
    val nickname: String = "",
    /** Whether the rest of a message after a zero byte shows only as its size. */
    val hideAfterZero: Boolean = false,
    /** Whether pictures from the camera or the gallery go to them as QOI. */
    val picturesAsQoi: Boolean = false,
) {
    val displayName: String get() = nickname.ifEmpty { name.ifEmpty { key.hex.take(SHORT_KEY) } }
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
    /** Whether the friend got it: incoming messages always are. */
    val delivered: Boolean,
    /** A file instead of text. */
    val file: FileTransfer? = null,
    /** A call instead of text: who called is [outgoing]. */
    val call: CallNote? = null,
    /** Set when the home refused to send it: the reason the home gave. */
    val refused: String? = null,
    /** On a linked profile, whether the home sent it. */
    val sent: Boolean = false,
)

/** The message as one line, for lists and notifications. [hideAfterZero] hides the rest after a zero byte. */
fun Message.preview(hideAfterZero: Boolean): String =
    when {
        file != null -> "📎 ${file.name}"
        call != null -> "${if (call.video) "📹" else "📞"} ${callText()}"
        else -> previewText(text, hideAfterZero)
    }

/** The [text] of a message as one line: "Location" for a place, else the text without quoted lines. */
fun previewText(
    text: String,
    hideAfterZero: Boolean,
): String = if (location(text) != null) "📍 Location" else shownText(unquoted(text), hideAfterZero)

/** A call in a chat: "Call, 3:21", "Missed call" and so on. */
fun Message.callText(): String {
    val call = call ?: return text
    val what = if (call.video) "Video call" else "Call"
    return when (call.outcome) {
        CallOutcome.ANSWERED -> "$what, ${duration(call.seconds)}"
        CallOutcome.MISSED -> if (outgoing) "$what, not answered" else "Missed ${what.lowercase()}"
        CallOutcome.DECLINED -> if (outgoing) "$what, declined" else "Declined ${what.lowercase()}"
    }
}

/** A call's length, like a phone shows it: 0:42, 3:21, 1:02:03. */
fun duration(seconds: Long): String =
    if (seconds >= 3600) {
        "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
    } else {
        "%d:%02d".format(seconds / 60, seconds % 60)
    }

data class CallNote(
    val video: Boolean,
    val outcome: CallOutcome,
    /** How long it lasted, if answered. */
    val seconds: Long,
)

/** How a call ended. The numbers are stored, so they stay as they are. */
enum class CallOutcome(
    val value: Int,
) {
    ANSWERED(0),

    /** Nobody answered: the caller gave up, or we were in another call. */
    MISSED(1),

    /** The one called said no. */
    DECLINED(2),
    ;

    companion object {
        fun of(value: Int) = entries.first { it.value == value }
    }
}

/** An output for the sound of a call on a phone. */
enum class AudioOutput {
    /** Held to the ear. */
    EARPIECE,

    /** The loudspeaker. */
    SPEAKER,

    /** A headset or headphones on a wire, or on USB. */
    WIRED,
    BLUETOOTH,
}

/** The one call there can be at a time. */
data class Call(
    val friend: FriendKey,
    /** We called. An incoming call rings until the user answers. */
    val outgoing: Boolean,
    /** Whether it was a video call when it started ringing. */
    val videoCall: Boolean,
    /** Both sides are in the call, since [started]. */
    val answered: Boolean = false,
    val started: Long = 0,
    /** What the friend sends now; while it rings, what they offer. */
    val friendAudio: Boolean = true,
    val friendVideo: Boolean = false,
    val muted: Boolean = false,
    /** Whether we send video. */
    val video: Boolean = false,
    val frontCamera: Boolean = true,
    /** The output for the sound of the call, on phones. */
    val output: AudioOutput = AudioOutput.EARPIECE,
    /** What doesn't work on our side, for the user. */
    val problem: String? = null,
    /** On a home: another device of the account has the call. */
    val onDevice: Boolean = false,
) {
    val ringing: Boolean get() = !answered
}

/** Whether a file can be shown as a picture in the chat. */
val FileTransfer.isImage: Boolean get() = name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "qoi")

/** Where a file transfer is. The numbers are stored, so they stay as they are. */
enum class FileState(
    val value: Int,
) {
    /** Offered and not accepted yet. */
    OFFERED(0),

    /** Accepted: moving, or waiting for the friend to come back online to go on. */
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
    /** How many bytes have arrived or gone. */
    val done: Long,
    /** The copy on this device: the whole file for sent ones, what arrived so far for received ones. */
    val file: File,
)

/** A profile's network options for toxcore: changing one restarts Tox. */
data class Settings(
    val udp: Boolean = true,
    val ipv6: Boolean = true,
    val localDiscovery: Boolean = true,
    /** A proxy for all of Tox's traffic, which then goes over TCP only. */
    val proxy: Proxy? = null,
    /** Bootstrap nodes of the user's own, a line each: host, port and DHT key. */
    val nodes: String = "",
) {
    /** The well-formed lines of [nodes]. */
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

/** The protocol of a [Settings.proxy]. The stored names stay as they are. */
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

/** A DHT key's length in hex. */
private const val DHT_KEY_HEX = 64

data class ClientState(
    val profile: Profile = Profile(),
    val friends: List<Friend> = emptyList(),
    val requests: List<FriendRequest> = emptyList(),
    val settings: Settings = Settings(),
    /** The open chat's messages, oldest first. */
    val chat: Chat? = null,
    /** How far the files moving now have got, in bytes: newer than their messages. */
    val progress: Map<MessageId, Long> = emptyMap(),
    /** The same for the files of the open group. */
    val groupProgress: Map<MessageId, Long> = emptyMap(),
    val groups: List<Group> = emptyList(),
    val invites: List<GroupInvite> = emptyList(),
    /** The open group's messages, oldest first. */
    val groupChat: GroupChat? = null,
    val call: Call? = null,
    /** Friends' files up to this size in bytes start without asking; 0 for none. */
    val autoAccept: Long = DEFAULT_AUTO_ACCEPT,
    /** The reason for a profile that can't open. */
    val problem: String? = null,
    /** For a linked profile: the account runs on another device. */
    val linked: Linked? = null,
    /** The devices of the account. The home is one of them. */
    val devices: List<Device> = emptyList(),
    /** Set once we have read the chats from disk. Before that, no chats doesn't mean a new profile. */
    val loaded: Boolean = false,
)

/** The default limit for accepting files without asking: 4 MiB. */
const val DEFAULT_AUTO_ACCEPT = 4L * 1024 * 1024

/** The default number of messages to search back for the original of a quote. */
const val DEFAULT_QUOTE_SEARCH = 100

/** The unread messages of chats that aren't muted now. */
fun ClientState.unreadNotMuted(now: Long): Int =
    friends.filter { !it.mute.on(now) }.sumOf { it.unread } + groups.filter { !it.mute.on(now) }.sumOf { it.unread }

data class Chat(
    val friend: FriendKey,
    val messages: List<Message>,
    val hasOlder: Boolean,
)

/** How much of a key the UI shows where a name is missing. */
const val SHORT_KEY = 8

/** A group's chat ID in hex, which names it in the store and the UI. */
@JvmInline
value class GroupId(
    val hex: String,
)

/** Someone in a group. Their key is the one they have in this group only. */
data class Peer(
    val key: String,
    val name: String,
    val role: ToxGroupRole,
    val status: ToxUserStatus,
    val self: Boolean,
) {
    val displayName: String get() = name.ifEmpty { key.take(SHORT_KEY) }
}

/** NGC groups, and the older conferences. The numbers are stored, so they stay as they are. */
enum class GroupKind(
    val value: Int,
) {
    GROUP(0),
    CONFERENCE(1),

    /** A conference with calls, which kTox takes part in by text. */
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
    /** Whether we're in: false while joining, or after losing the connection. */
    val connected: Boolean,
    /** Everyone there, us too, moderators first. */
    val peers: List<Peer>,
    val selfRole: ToxGroupRole,
    val password: String,
    val peerLimit: Int,
    val topicLocked: Boolean,
    val unread: Int,
    val last: GroupMessage?,
    /** Why joining failed, if it did. */
    val problem: String?,
    val mute: Mute? = null,
    val draft: Draft = Draft(),
    val kind: GroupKind = GroupKind.GROUP,
    /** The key of the relay bot member: its messages carry other names, as "<name> text". */
    val relayBot: String? = null,
    /** The keys of ignored members. Their messages don't show. */
    val ignored: Set<String> = emptySet(),
) {
    val displayName: String get() = name.ifEmpty { id.hex.take(SHORT_KEY) }
    val moderator: Boolean get() = selfRole == ToxGroupRole.FOUNDER || selfRole == ToxGroupRole.MODERATOR
    val canSetTopic: Boolean get() = moderator || (!topicLocked && selfRole != ToxGroupRole.OBSERVER)
}

data class GroupMessage(
    val id: MessageId,
    val group: GroupId,
    val peerKey: String,
    val peerName: String,
    val outgoing: Boolean,
    val action: Boolean,
    /** Sent to one person only. */
    val private: Boolean,
    val text: String,
    val time: Long,
    /** For ours: whether toxcore took it. Groups have no receipts. */
    val sent: Boolean,
    /** The recipient of an outgoing private message. */
    val to: Recipient? = null,
    /** A file shared in the group instead of text. */
    val file: FileTransfer? = null,
    /** Set when the home refused to send it: the reason the home gave. */
    val refused: String? = null,
)

/** A relayed message: the sender name from the relay bot, and the text. */
data class Relayed(
    val name: String,
    val text: String,
)

/** The sender name and text of [message] for display. Relayed messages show the name from the relay bot. */
fun Group.said(message: GroupMessage): Relayed =
    relayed(message) ?: Relayed(message.peerName.ifEmpty { message.peerKey.take(SHORT_KEY) }, message.text)

/**
 * [message] as it came from someone else through the group's relay bot, or null if it didn't. The names of
 * the members help tell where a relayed name with "> " in it ends.
 */
fun Group.relayed(message: GroupMessage): Relayed? =
    if (message.outgoing || message.peerKey != relayBot) {
        null
    } else {
        relayed(peers.filter { it.key != relayBot }.map { it.name }, message.text)
    }

data class GroupInvite(
    val friend: FriendKey,
    val name: String,
    /** toxcore's invite data in hex: it's what accepting needs. */
    val data: String,
    val time: Long,
    val kind: GroupKind = GroupKind.GROUP,
)

data class GroupChat(
    val group: GroupId,
    val messages: List<GroupMessage>,
    val hasOlder: Boolean,
)
