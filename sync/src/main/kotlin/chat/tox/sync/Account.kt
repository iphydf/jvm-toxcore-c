package chat.tox.sync

import java.util.TreeMap

// State of an account, from its graph's events.

data class Friend(
    val wanted: Boolean,
    /** Waiting for an answer. */
    val request: String?,
)

/**
 * A chat shown as part of another ([into]), with the key of the bot relaying
 * between them in each.
 */
data class Merge(
    val bot: PublicKey,
    val into: ChatId,
    val intoBot: PublicKey,
)

/** An invite's state, from its last answer and what the home did with it. */
sealed class InviteStatus {
    data object Pending : InviteStatus()

    /** Accepted, but the home hasn't joined yet. */
    data object Joining : InviteStatus()

    data class Joined(
        val chat: ChatId,
    ) : InviteStatus()

    /** The home couldn't join. [needsPassword] if it was a missing or wrong password. */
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
    /** From the last accept. */
    val password: String?,
    /** The chat the home joined, even if it turned the home away later. */
    val chat: ChatId?,
) {
    /** Whether accepting can still join. A chat that turned the home away has used it up. */
    val isOpen: Boolean
        get() =
            when (status) {
                InviteStatus.Pending, InviteStatus.Joining -> true
                is InviteStatus.Failed -> chat == null
                else -> false
            }
}

class AccountState {
    /** Kept ones only (live facts are only in sessions). */
    val facts = Facts()
    val friends = TreeMap<PublicKey, Friend>()
    val merges = TreeMap<ChatId, Merge>()
    val relayBots = TreeMap<ChatId, PublicKey>()

    /** Rank and ID of the last event read, per conversation. */
    val read = TreeMap<GraphId, Pair<ULong, EventId>>()
    val settings = TreeMap<Scope, TreeMap<ULong, Kept>>()

    /** By their [Content.ChatInvite] events. */
    val invites = TreeMap<EventId, Invite>()

    /** With their names. */
    val devices = TreeMap<PublicKey, String>()

    /**
     * Chat the home founded or joined for each [Content.NewChat] and
     * [Content.JoinChat] event. Null if Tox refused.
     */
    val chats = TreeMap<EventId, ChatId?>()

    val joinedChats: List<ChatId>
        get() = facts.all().mapNotNull { (s, v) -> if (s is Subject.Chat && v == Value.Joined(true)) s.chat else null }

    /** Applied after all events of lower rank. */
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
        /** Events in rank order, so the last writer wins. */
        fun of(
            g: GraphId,
            store: EventStore,
        ): AccountState = AccountState().apply { for ((i, e) in store.byRank(g)) apply(i, e.content) }
    }
}
