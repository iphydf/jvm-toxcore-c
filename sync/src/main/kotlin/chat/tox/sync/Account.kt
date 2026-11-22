package chat.tox.sync

import java.util.TreeMap

// Build account state from graph events.

data class Friend(
    val wanted: Boolean,
    /** Pending friend request message until a reply arrives. */
    val request: String?,
)

/**
 * A chat shown as part of the chat [into]. A bot relays messages between the
 * two chats, with key [bot] in this chat and [intoBot] in [into].
 */
data class Merge(
    val bot: PublicKey,
    val into: ChatId,
    val intoBot: PublicKey,
)

sealed class InviteStatus {
    data object Pending : InviteStatus()

    /** User accepted. The home is still joining. */
    data object Joining : InviteStatus()

    data class Joined(
        val chat: ChatId,
    ) : InviteStatus()

    /** The home couldn't join. [needsPassword] is true if the password was missing or wrong. */
    data class Failed(
        val needsPassword: Boolean,
    ) : InviteStatus()

    data object Declined : InviteStatus()
}

data class Invite(
    val from: PublicKey,
    val kind: ChatKind,
    val name: String,
    val data: Bytes,
    val status: InviteStatus,
    /** The password from the last accept. */
    val password: String?,
    /** The chat the home joined. This stays set even if a later join fails. */
    val chat: ChatId?,
) {
    /** True if accepting can still join a chat. Once the home has joined with an invite, it's used up. */
    val isOpen: Boolean
        get() =
            when (status) {
                InviteStatus.Pending, InviteStatus.Joining -> true
                is InviteStatus.Failed -> chat == null
                else -> false
            }
}

/** Web Push endpoint of a device: the [url], the P-256 public [key], the [auth] secret, and whether to send a [preview]. */
data class PushEndpoint(
    val url: String,
    val key: Bytes,
    val auth: Bytes,
    val preview: Boolean = false,
)

/**
 * Self-description of a device. [host] is the device name of a phone, or the host name of a computer. [accounts] are
 * the accounts the client holds.
 */
data class DeviceInfo(
    val app: String,
    val host: String,
    val os: String,
    val accounts: List<HeldAccount>,
)

class AccountState {
    /** Store persistent facts here. A session carries live facts. */
    val facts = Facts()
    val friends = TreeMap<PublicKey, Friend>()
    val merges = TreeMap<ChatId, Merge>()
    val relayBots = TreeMap<ChatId, PublicKey>()

    /** Store the highest [Content.ReadUpTo] rank and ID per conversation. */
    val read = TreeMap<GraphId, Pair<ULong, EventId>>()
    val settings = TreeMap<Scope, TreeMap<ULong, Kept>>()

    /** Invites, by their [Content.ChatInvite] events. */
    val invites = TreeMap<EventId, Invite>()

    /** Map public keys to names. */
    val devices = TreeMap<PublicKey, String>()

    /** Web Push endpoints by device key. */
    val pushEndpoints = TreeMap<PublicKey, PushEndpoint>()

    /** Device descriptions by device key. */
    val deviceInfos = TreeMap<PublicKey, DeviceInfo>()

    /**
     * The chat the home founded or joined for each [Content.NewChat] and
     * [Content.JoinChat] event. Null if Tox refused.
     */
    val chats = TreeMap<EventId, ChatId?>()

    val joinedChats: List<ChatId>
        get() = facts.all().mapNotNull { (s, v) -> if (s is Subject.Chat && v == Value.Joined(true)) s.chat else null }

    /** Apply an event. Call this after all events of lower rank. */
    fun apply(
        i: EventId,
        c: Content,
    ) {
        when (c) {
            is Content.Fact -> {
                facts.set(c.subject, c.value)
            }

            is Content.WantFriend -> {
                friends[c.pk] = Friend(true, null)
            }

            is Content.UnwantFriend -> {
                friends[c.pk] = Friend(false, null)
            }

            is Content.ReadUpTo -> {
                read.merge(c.graph, c.rank to c.event) { old, new ->
                    maxOf(old, new, compareBy({ it.first }, { it.second }))
                }
            }

            is Content.FriendRequest -> {
                friends[c.pk] = (friends[c.pk] ?: Friend(false, null)).copy(request = c.message)
            }

            is Content.MergeChat -> {
                if (c.merged) merges[c.chat] = Merge(c.bot, c.into, c.intoBot) else merges.remove(c.chat)
            }

            is Content.RelayBot -> {
                if (c.relays) relayBots[c.chat] = c.bot else relayBots.remove(c.chat)
            }

            is Content.SettingContent -> {
                settings.getOrPut(c.scope) { TreeMap() }[c.setting.value.kind] = c.setting
            }

            is Content.ClearSetting -> {
                val kinds = settings[c.scope]
                if (kinds != null) {
                    kinds.remove(c.settingKind.toULong())
                    if (kinds.isEmpty()) settings.remove(c.scope)
                }
            }

            is Content.ChatInvite -> {
                invites[i] = Invite(c.from, c.kind, c.name, c.invite, InviteStatus.Pending, null, null)
            }

            is Content.AnswerInvite -> {
                invited(c.invite) {
                    it.copy(status = if (c.join) InviteStatus.Joining else InviteStatus.Declined, password = c.password)
                }
            }

            is Content.InviteJoined -> {
                invited(c.invite) {
                    it.copy(
                        status = c.chat?.let(InviteStatus::Joined) ?: InviteStatus.Failed(c.needsPassword),
                        chat = c.chat ?: it.chat,
                    )
                }
            }

            is Content.Device -> {
                devices[c.pk] = c.name
            }

            is Content.DeviceGone -> {
                devices.remove(c.pk)
                pushEndpoints.remove(c.pk)
                deviceInfos.remove(c.pk)
            }

            is Content.PushEndpoint -> {
                if (c.url.isEmpty()) {
                    pushEndpoints.remove(c.device)
                } else {
                    pushEndpoints[c.device] = PushEndpoint(c.url, c.key, c.auth, c.preview)
                }
            }

            is Content.DeviceInfo -> {
                deviceInfos[c.device] = DeviceInfo(c.app, c.host, c.os, c.accounts)
            }

            is Content.ChatJoined -> {
                chats[c.intent] = c.chat
            }

            else -> {}
        }
    }

    private fun invited(
        invite: EventId,
        f: (Invite) -> Invite,
    ) {
        invites[invite]?.let { invites[invite] = f(it) }
    }

    companion object {
        /** Build the state from events in rank order, so the last writer wins. */
        fun of(
            g: GraphId,
            store: EventStore,
        ): AccountState = AccountState().apply { for ((i, e) in store.byRank(g)) apply(i, e.content) }
    }
}
